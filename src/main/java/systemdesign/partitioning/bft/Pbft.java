package systemdesign.partitioning.bft;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * PBFT (Castro e Liskov, 1999) simplificado, numa rede simulada por eventos discretos.
 *
 * <p>n = 3f + 1 réplicas, a réplica {@code view mod n} é a primária. Caso normal: o cliente manda o pedido
 * a todas; a primária atribui um número de sequência (PRE-PREPARE); cada backup difunde PREPARE;
 * com o pre-prepare e 2f prepares iguais de backups distintos a réplica fica "preparada" e difunde COMMIT;
 * com 2f + 1 commits iguais ela executa em ordem de sequência e responde ao cliente, que aceita quando
 * recebe f + 1 respostas iguais.
 *
 * <p>Também tem checkpoint a cada K pedidos (estável com 2f + 1 iguais, o log abaixo dele é descartado),
 * janela de sequência [h, h + L], troca de visão por timeout com certificados de "preparado",
 * regra de adesão com f + 1 VIEW-CHANGE e transferência de estado modelada.
 *
 * <p>Premissas declaradas: assinaturas/MACs são modelados — a rede conhece o remetente real e, com
 * autenticação ligada, a réplica descarta mensagem cujo remetente declarado não é o real (sem criptografia).
 * O digest de um pedido é o próprio texto do pedido. O estado é um contador; a "transferência de estado"
 * copia o estado do checkpoint certificado.
 */
final class Pbft {

    enum T { REQUEST, PRE_PREPARE, PREPARE, COMMIT, REPLY, CHECKPOINT, VIEW_CHANGE, NEW_VIEW }

    /** Comportamento de uma réplica. */
    enum Kind { HONEST, CRASH, EQUIVOCATE, LIAR }

    record Options(int n, long hopUs, double jitterMeanUs, double spikeProb, long spikeUs, long timeoutUs,
                   int ckptK, int window, boolean auth, long seed) {
        int f() {
            return (n - 1) / 3;
        }
    }

    static final String NULL_REQ = "null";

    static final class Msg {
        T t;
        int view, seq, from, realFrom, to;
        String req;     // pedido (ou digest) e, no CHECKPOINT, o digest do estado
        long result;    // REPLY
        int ts;         // REPLY
        Object body;    // VIEW_CHANGE / NEW_VIEW
    }

    record Cert(int view, String req) {
    }

    record VcBody(int h, String ckptState, TreeMap<Integer, Cert> p) {
    }

    record NvBody(Map<Integer, VcBody> v, int minS, TreeMap<Integer, String> o) {
    }

    private record Ev(long at, long order, Msg msg, int node, int kind, int token, String req) {
    }

    // ------------------------------------------------------------------ estatísticas
    final EnumMap<T, Long> sent = new EnumMap<>(T.class);
    long rejectedAuth;
    long stateTransfers;
    long safetyViolations;
    int maxViewInstalled;
    int viewChangesStarted;
    long[] received;
    int maxStoredMsgs;
    final List<Long> latenciesUs = new ArrayList<>();
    final List<Long> completionsUs = new ArrayList<>();
    long firstReplyWrong, firstReplyTotal, acceptedWrong;
    final List<Long> firstReplyLatUs = new ArrayList<>();
    /** seq → pedido executado pela primeira réplica honesta (para checar segurança). */
    final Map<Integer, String> honestExec = new HashMap<>();
    final Map<String, Long> honestResult = new HashMap<>();

    final Options o;
    final int n, f;
    final Replica[] r;
    final List<Client> clients = new ArrayList<>();
    private final PriorityQueue<Ev> q = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at)
            : Long.compare(a.order, b.order));
    private long order;
    long now;
    private final Rng rng;
    private Consumer<String> trace;

    Pbft(Options o) {
        this.o = o;
        this.n = o.n;
        this.f = o.f();
        this.rng = new Rng(o.seed);
        r = new Replica[n];
        for (int i = 0; i < n; i++) r[i] = new Replica(i);
        received = new long[n];
        for (T t : T.values()) sent.put(t, 0L);
    }

    void trace(Consumer<String> t) {
        this.trace = t;
    }

    private void log(String s) {
        if (trace != null) trace.accept(String.format("t=%5.1f ms  %s", now / 1000.0, s));
    }

    int primary(int view) {
        return Math.floorMod(view, n);
    }

    long sentTotal() {
        long s = 0;
        for (long v : sent.values()) s += v;
        return s;
    }

    // ------------------------------------------------------------------ rede
    private void send(Msg m) {
        sent.merge(m.t, 1L, Long::sum);
        long d = o.hopUs;
        if (o.jitterMeanUs > 0) d += Math.round(rng.exp(o.jitterMeanUs));
        if (o.spikeProb > 0 && rng.nextDouble() < o.spikeProb) d += o.spikeUs;
        q.add(new Ev(now + d, order++, m, -1, 0, 0, null));
    }

    private Msg msg(T t, int from, int to, int view, int seq, String req) {
        Msg m = new Msg();
        m.t = t;
        m.from = from;
        m.realFrom = from;
        m.to = to;
        m.view = view;
        m.seq = seq;
        m.req = req;
        return m;
    }

    private void timer(long at, int node, int kind, int token, String req) {
        q.add(new Ev(at, order++, null, node, kind, token, req));
    }

    // ------------------------------------------------------------------ cliente
    final class Client {
        final int id;
        final int total;
        final long thinkUs;
        int ts;
        long sentAt;
        boolean firstSeen;
        boolean accepted;
        final Map<Long, Set<Integer>> votes = new HashMap<>();
        int matchNeeded;
        int done;
        int amount = 1;

        Client(int id, int total, long thinkUs) {
            this.id = id;
            this.total = total;
            this.thinkUs = thinkUs;
            this.matchNeeded = f + 1;
        }

        String req() {
            return "c" + id + "#" + ts + ":+" + amount;
        }

        void next() {
            if (done >= total) return;
            ts++;
            votes.clear();
            firstSeen = false;
            accepted = false;
            sentAt = now;
            for (int i = 0; i < n; i++) {
                Msg m = msg(T.REQUEST, -1, i, 0, 0, req());
                send(m);
            }
        }

        void onReply(Msg m) {
            if (m.ts != ts || accepted || done >= total) return;
            String rq = req();
            if (!firstSeen) {
                firstSeen = true;
                firstReplyTotal++;
                firstReplyLatUs.add(now - sentAt);
                Long truth = honestResult.get(rq);
                if (truth == null || truth != m.result) firstReplyWrong++;
            }
            Set<Integer> s = votes.computeIfAbsent(m.result, k -> new HashSet<>());
            s.add(m.realFrom);
            if (s.size() >= matchNeeded) {
                accepted = true;
                Long truth = honestResult.get(rq);
                if (truth == null || truth != m.result) acceptedWrong++;
                latenciesUs.add(now - sentAt);
                completionsUs.add(now);
                done++;
                if (done < total) {
                    long at = now + thinkUs;
                    timer(at, -100 - id, 9, 0, null);
                }
            }
        }
    }

    Client addClient(int total, long thinkUs, long startUs) {
        Client c = new Client(clients.size(), total, thinkUs);
        clients.add(c);
        timer(startUs, -100 - c.id, 9, 0, null);
        return c;
    }

    // ------------------------------------------------------------------ réplica
    final class Replica {
        final int id;
        Kind kind = Kind.HONEST;
        long crashAtUs = Long.MAX_VALUE;
        /** EQUIVOCATE: bit i ligado = manda o pedido "B" ao backup i na seq 1. */
        int eqMask;
        /** EQUIVOCATE: 0 = não vota, 1 = manda COMMIT de A, 2 = de B, 3 = de ambos. */
        int eqVotes;
        /** EQUIVOCATE: forja PREPARE/COMMIT em nome dos outros backups. */
        boolean forge;

        int view;
        boolean inVC;
        int vcTarget;
        int vcToken;
        boolean vcTimerOn;

        final Map<Long, String> pp = new HashMap<>();                 // (view, seq) → pedido
        final Map<String, Set<Integer>> prepares = new HashMap<>();   // view|seq|req → remetentes
        final Map<String, Set<Integer>> commits = new HashMap<>();
        final Set<String> commitSent = new HashSet<>();
        final TreeMap<Integer, Cert> prepared = new TreeMap<>();     // seq → certificado de maior visão
        final TreeMap<Integer, String> committed = new TreeMap<>();
        final TreeMap<Integer, Integer> stored = new TreeMap<>();     // seq → mensagens guardadas

        int lastExec;
        long state;
        final Map<Integer, Integer> lastTs = new HashMap<>();
        final Map<Integer, Long> lastResult = new HashMap<>();

        int h;                                   // checkpoint estável
        String hState = "0|";
        final Map<Integer, Map<String, Set<Integer>>> ckpts = new HashMap<>();

        final LinkedHashMap<String, Long> pending = new LinkedHashMap<>();
        final Set<String> assigned = new HashSet<>();
        int nextSeq = 1;

        long vcSinceUs, vcTimeUs;
        int timerToken;
        boolean timerOn;
        String timerReq;

        final Map<Integer, Map<Integer, VcBody>> vcs = new HashMap<>();
        final Set<Integer> nvSent = new HashSet<>();
        /** PRE-PREPARE/PREPARE/COMMIT de visões futuras, reprocessados ao entrar na visão. */
        final List<Msg> future = new ArrayList<>();

        Replica(int id) {
            this.id = id;
        }

        boolean alive() {
            return !(kind == Kind.CRASH && now >= crashAtUs);
        }

        boolean honest() {
            return kind == Kind.HONEST || (kind == Kind.CRASH && now < crashAtUs);
        }

        boolean isPrimary() {
            return primary(view) == id;
        }

        private void broadcast(T t, int v, int seq, String req, Object body) {
            for (int j = 0; j < n; j++) {
                if (j == id) continue;
                Msg m = msg(t, id, j, v, seq, req);
                m.body = body;
                send(m);
            }
        }

        private boolean inWindow(int seq) {
            return seq > h && seq <= h + o.window;
        }

        int storedTotal;

        private void store(int seq) {
            stored.merge(seq, 1, Integer::sum);
            storedTotal++;
            if (storedTotal > maxStoredMsgs) maxStoredMsgs = storedTotal;
        }

        // ---------------------------------------------------------- recepção
        void receive(Msg m) {
            if (!alive()) return;
            if (m.t != T.REQUEST) {
                received[id]++;
                if (o.auth && m.from != m.realFrom) {
                    rejectedAuth++;
                    return;
                }
            }
            if (kind == Kind.EQUIVOCATE && nextSeq > 1) return; // depois de equivocar fica calada
            switch (m.t) {
                case REQUEST -> onRequest(m.req);
                case PRE_PREPARE -> onPrePrepare(m);
                case PREPARE -> onPrepare(m);
                case COMMIT -> onCommit(m);
                case CHECKPOINT -> onCheckpoint(m);
                case VIEW_CHANGE -> onViewChange(m);
                case NEW_VIEW -> onNewView(m);
                default -> {
                }
            }
        }

        void onRequest(String req) {
            if (executed(req) || pending.containsKey(req)) return;
            pending.put(req, now);
            if (isPrimary() && !inVC) assignPending();
            else startTimerIfNeeded();
        }

        boolean executed(String req) {
            if (req.equals(NULL_REQ)) return false;
            int c = client(req), ts = ts(req);
            return lastTs.getOrDefault(c, 0) >= ts;
        }

        // ---------------------------------------------------------- primária
        void assignPending() {
            if (kind == Kind.EQUIVOCATE) {
                equivocate();
                return;
            }
            for (String req : new ArrayList<>(pending.keySet())) {
                if (assigned.contains(req) || executed(req)) continue;
                if (nextSeq > h + o.window) return; // janela cheia: espera checkpoint
                int seq = nextSeq++;
                assigned.add(req);
                pp.put(key(view, seq), req);
                store(seq);
                log("r" + id + " PRE-PREPARE v" + view + " s" + seq + " " + req);
                broadcast(T.PRE_PREPARE, view, seq, req, null);
                check(view, seq, req);
            }
        }

        /** Primária maliciosa da visão 0: a seq 1 recebe A para uns backups e B para outros. */
        void equivocate() {
            if (pending.size() < 2 || nextSeq > 1) return;
            List<String> reqs = new ArrayList<>(pending.keySet());
            String a = reqs.get(0), b = reqs.get(1);
            nextSeq = 2;
            StringBuilder who = new StringBuilder();
            for (int j = 0; j < n; j++) if (j != id) who.append(" r").append(j).append(((eqMask >> j) & 1) == 1 ? "←B" : "←A");
            log("r" + id + " PRE-PREPARE v0 s1 com valores diferentes:" + who + (eqVotes == 0 ? "" : " e vota COMMIT em "
                    + (eqVotes == 1 ? "A" : eqVotes == 2 ? "B" : "A e B")));
            for (int j = 0; j < n; j++) {
                if (j == id) continue;
                String v = ((eqMask >> j) & 1) == 1 ? b : a;
                send(msg(T.PRE_PREPARE, id, j, 0, 1, v));
                if (forge) {
                    for (int k = 0; k < n; k++) {
                        if (k == id || k == j) continue;
                        Msg p = msg(T.PREPARE, k, j, 0, 1, v);
                        p.realFrom = id;
                        send(p);
                        Msg c = msg(T.COMMIT, k, j, 0, 1, v);
                        c.realFrom = id;
                        send(c);
                    }
                }
            }
            for (int j = 0; j < n; j++) {
                if (j == id) continue;
                if ((eqVotes & 1) != 0) send(msg(T.COMMIT, id, j, 0, 1, a));
                if ((eqVotes & 2) != 0) send(msg(T.COMMIT, id, j, 0, 1, b));
            }
        }

        // ---------------------------------------------------------- caso normal
        void onPrePrepare(Msg m) {
            if (m.view > view) {
                future.add(m);
                return;
            }
            if (inVC || m.view != view || m.from != primary(view) || !inWindow(m.seq)) return;
            acceptPrePrepare(m.view, m.seq, m.req);
        }

        void acceptPrePrepare(int v, int seq, String req) {
            long k = key(v, seq);
            String old = pp.get(k);
            if (old != null) return; // já aceitou um pre-prepare para (v, seq): ignora o outro
            pp.put(k, req);
            store(seq);
            if (!req.equals(NULL_REQ) && !executed(req) && !pending.containsKey(req)) pending.put(req, now);
            if (primary(v) != id) {
                String pk = v + "|" + seq + "|" + req;
                prepares.computeIfAbsent(pk, x -> new HashSet<>()).add(id);
                store(seq);
                broadcast(T.PREPARE, v, seq, req, null);
            }
            startTimerIfNeeded();
            check(v, seq, req);
        }

        void onPrepare(Msg m) {
            if (m.view > view) {
                future.add(m);
                return;
            }
            if (inVC || m.view != view || !inWindow(m.seq) || m.from == primary(m.view)) return;
            String pk = m.view + "|" + m.seq + "|" + m.req;
            if (prepares.computeIfAbsent(pk, x -> new HashSet<>()).add(m.from)) store(m.seq);
            check(m.view, m.seq, m.req);
        }

        void onCommit(Msg m) {
            if (m.view > view) {
                future.add(m);
                return;
            }
            if (inVC || m.view != view || !inWindow(m.seq)) return;
            String pk = m.view + "|" + m.seq + "|" + m.req;
            if (commits.computeIfAbsent(pk, x -> new HashSet<>()).add(m.from)) store(m.seq);
            check(m.view, m.seq, m.req);
        }

        boolean isPrepared(int v, int seq, String req) {
            String p = pp.get(key(v, seq));
            if (p == null || !p.equals(req)) return false;
            Set<Integer> s = prepares.get(v + "|" + seq + "|" + req);
            return s != null && s.size() >= 2 * f;
        }

        void check(int v, int seq, String req) {
            if (!isPrepared(v, seq, req)) return;
            String pk = v + "|" + seq + "|" + req;
            Cert c = prepared.get(seq);
            if (c == null || c.view < v) prepared.put(seq, new Cert(v, req));
            if (commitSent.add(pk)) {
                commits.computeIfAbsent(pk, x -> new HashSet<>()).add(id);
                store(seq);
                log("r" + id + " preparada  v" + v + " s" + seq + " " + req + " → COMMIT");
                broadcast(T.COMMIT, v, seq, req, null);
            }
            Set<Integer> cs = commits.get(pk);
            if (cs != null && cs.size() >= 2 * f + 1 && !committed.containsKey(seq) && seq > lastExec) {
                committed.put(seq, req);
                log("r" + id + " confirmada v" + v + " s" + seq + " " + req);
                executeReady();
            }
        }

        void executeReady() {
            while (committed.containsKey(lastExec + 1)) {
                int seq = ++lastExec;
                String req = committed.get(seq);
                if (honest()) {
                    String prev = honestExec.putIfAbsent(seq, req);
                    if (prev != null && !prev.equals(req)) safetyViolations++;
                }
                if (!req.equals(NULL_REQ)) {
                    int c = client(req), ts = ts(req);
                    if (lastTs.getOrDefault(c, 0) < ts) {
                        state += amount(req);
                        lastTs.put(c, ts);
                        lastResult.put(c, state);
                        if (honest()) {
                            Long prev = honestResult.putIfAbsent(req, state);
                            if (prev != null && prev != state) safetyViolations++;
                        }
                    }
                    pending.remove(req);
                    if (lastTs.get(c) == ts) reply(c, ts, lastResult.get(c));
                }
                if (seq % o.ckptK == 0) {
                    String st = stateString();
                    ckpts.computeIfAbsent(seq, x -> new HashMap<>()).computeIfAbsent(st, x -> new HashSet<>()).add(id);
                    broadcast(T.CHECKPOINT, view, seq, st, null);
                    tryStable(seq, st);
                }
            }
            restartTimer();
            if (isPrimary() && !inVC) assignPending();
        }

        void reply(int c, int ts, long result) {
            Msg m = msg(T.REPLY, id, -1, view, 0, null);
            m.ts = ts;
            m.result = kind == Kind.LIAR ? result + 1000 : result;
            m.to = -100 - c;
            send(m);
        }

        String stateString() {
            StringBuilder b = new StringBuilder().append(state).append('|');
            new TreeMap<>(lastTs).forEach((c, t) -> b.append(c).append(':').append(t).append(':')
                    .append(lastResult.get(c)).append(','));
            return b.toString();
        }

        void loadState(String st) {
            String[] parts = st.split("\\|", -1);
            state = Long.parseLong(parts[0]);
            lastTs.clear();
            lastResult.clear();
            if (parts.length > 1 && !parts[1].isEmpty()) {
                for (String e : parts[1].split(",")) {
                    if (e.isEmpty()) continue;
                    String[] x = e.split(":");
                    lastTs.put(Integer.parseInt(x[0]), Integer.parseInt(x[1]));
                    lastResult.put(Integer.parseInt(x[0]), Long.parseLong(x[2]));
                }
            }
            pending.keySet().removeIf(this::executed);
        }

        // ---------------------------------------------------------- checkpoint
        void onCheckpoint(Msg m) {
            if (m.seq <= h) return;
            if (ckpts.computeIfAbsent(m.seq, x -> new HashMap<>()).computeIfAbsent(m.req, x -> new HashSet<>())
                    .add(m.from)) {
                tryStable(m.seq, m.req);
            }
        }

        void tryStable(int seq, String st) {
            Set<Integer> s = ckpts.get(seq).get(st);
            if (s.size() < 2 * f + 1 || seq <= h) return;
            install(seq, st);
        }

        void install(int seq, String st) {
            if (seq <= h) return;
            h = seq;
            hState = st;
            if (lastExec < seq) {
                loadState(st);
                lastExec = seq;
                stateTransfers++;
            }
            if (nextSeq <= seq) nextSeq = seq + 1;
            // coleta de lixo: tudo com seq ≤ h sai do log
            var gone = stored.headMap(seq, true);
            for (int c : gone.values()) storedTotal -= c;
            gone.clear();
            committed.headMap(seq, true).clear();
            prepared.headMap(seq, true).clear();
            pp.keySet().removeIf(k -> (int) (k & 0xffffffffL) <= seq);
            prepares.keySet().removeIf(k -> seqOf(k) <= seq);
            commits.keySet().removeIf(k -> seqOf(k) <= seq);
            commitSent.removeIf(k -> seqOf(k) <= seq);
            ckpts.keySet().removeIf(k -> k < seq);
            executeReady();
        }

        // ---------------------------------------------------------- timers
        void startTimerIfNeeded() {
            if (timerOn || inVC || isPrimary() || pending.isEmpty() || !alive()) return;
            timerOn = true;
            timerReq = pending.keySet().iterator().next();
            timer(now + o.timeoutUs, id, 1, ++timerToken, timerReq);
        }

        void restartTimer() {
            if (!timerOn) {
                startTimerIfNeeded();
                return;
            }
            if (!pending.containsKey(timerReq)) {
                timerOn = false;
                timerToken++;
                startTimerIfNeeded();
            }
        }

        void onTimer(int token, String req) {
            if (!alive() || token != timerToken || !timerOn) return;
            timerOn = false;
            if (!pending.containsKey(req)) {
                startTimerIfNeeded();
                return;
            }
            log("r" + id + " timeout esperando " + req + " → VIEW-CHANGE v" + (view + 1));
            startViewChange(view + 1);
        }

        void onVcTimer(int token, int target) {
            if (!alive() || token != vcToken || !inVC || vcTarget != target) return;
            log("r" + id + " NEW-VIEW v" + target + " não veio → VIEW-CHANGE v" + (target + 1));
            startViewChange(target + 1);
        }

        // ---------------------------------------------------------- troca de visão
        void startViewChange(int target) {
            if (inVC && vcTarget >= target) return;
            if (!inVC) vcSinceUs = now;
            inVC = true;
            vcTarget = target;
            vcTimerOn = false;
            vcToken++;
            timerOn = false;
            timerToken++;
            viewChangesStarted++;
            TreeMap<Integer, Cert> p = new TreeMap<>(prepared.tailMap(h, false));
            VcBody b = new VcBody(h, hState, p);
            vcs.computeIfAbsent(target, x -> new HashMap<>()).put(id, b);
            broadcast(T.VIEW_CHANGE, target, 0, null, b);
            afterVc(target);
        }

        void onViewChange(Msg m) {
            if (m.view <= view) return;
            vcs.computeIfAbsent(m.view, x -> new HashMap<>()).put(m.from, (VcBody) m.body);
            // regra de adesão: f + 1 réplicas pedindo visões acima da minha → entro na menor delas
            int mine = inVC ? vcTarget : view;
            Set<Integer> senders = new HashSet<>();
            int smallest = Integer.MAX_VALUE;
            for (var e : vcs.entrySet()) {
                if (e.getKey() <= mine) continue;
                senders.addAll(e.getValue().keySet());
                smallest = Math.min(smallest, e.getKey());
            }
            senders.remove(id);
            if (senders.size() >= f + 1 && smallest != Integer.MAX_VALUE) startViewChange(smallest);
            afterVc(m.view);
        }

        void afterVc(int target) {
            if (!inVC || target != vcTarget) return;
            Map<Integer, VcBody> got = vcs.getOrDefault(target, Map.of());
            if (got.size() < 2 * f + 1) return;
            if (!vcTimerOn) {
                vcTimerOn = true;
                long t = o.timeoutUs << Math.min(20, Math.max(0, target - view));
                timer(now + t, id, 2, vcToken, String.valueOf(target));
            }
            if (primary(target) == id && nvSent.add(target)) {
                Map<Integer, VcBody> v = new TreeMap<>();
                for (var e : got.entrySet()) {
                    if (v.size() == 2 * f + 1) break;
                    v.put(e.getKey(), e.getValue());
                }
                NvBody nb = computeNewView(v);
                log("r" + id + " NEW-VIEW v" + target + " (minS=" + nb.minS + ", reproposta " + nb.o + ")");
                broadcast(T.NEW_VIEW, target, 0, null, nb);
                enterView(target, nb);
            }
        }

        NvBody computeNewView(Map<Integer, VcBody> v) {
            int minS = 0;
            String minState = "0|";
            int maxS = 0;
            for (VcBody b : v.values()) {
                if (b.h > minS) {
                    minS = b.h;
                    minState = b.ckptState;
                }
                if (!b.p.isEmpty()) maxS = Math.max(maxS, b.p.lastKey());
            }
            TreeMap<Integer, String> out = new TreeMap<>();
            for (int s = minS + 1; s <= maxS; s++) {
                Cert best = null;
                for (VcBody b : v.values()) {
                    Cert c = b.p.get(s);
                    if (c != null && (best == null || c.view > best.view)) best = c;
                }
                out.put(s, best == null ? NULL_REQ : best.req);
            }
            Map<Integer, VcBody> vv = new TreeMap<>(v);
            vv.put(-1, new VcBody(minS, minState, new TreeMap<>()));
            return new NvBody(vv, minS, out);
        }

        void onNewView(Msg m) {
            if (m.view <= view || m.from != primary(m.view)) return;
            NvBody nb = (NvBody) m.body;
            Map<Integer, VcBody> v = new TreeMap<>(nb.v);
            v.remove(-1);
            if (v.size() < 2 * f + 1 || !computeNewView(v).o.equals(nb.o)) return; // O não confere: ignora
            enterView(m.view, nb);
        }

        void enterView(int v, NvBody nb) {
            if (inVC) vcTimeUs += now - vcSinceUs;
            view = v;
            inVC = true; // continua fechado até instalar o checkpoint e as repropostas
            vcTimerOn = false;
            vcToken++;
            timerOn = false;
            timerToken++;
            if (v > maxViewInstalled) maxViewInstalled = v;
            vcs.keySet().removeIf(k -> k <= v);
            assigned.clear();
            VcBody minB = nb.v.get(-1);
            if (nb.minS > h) install(nb.minS, minB.ckptState);
            int maxS = nb.o.isEmpty() ? h : nb.o.lastKey();
            nextSeq = Math.max(h, maxS) + 1;
            for (var e : nb.o.entrySet()) {
                if (e.getKey() <= h) continue;
                assigned.add(e.getValue());
                acceptPrePrepare(v, e.getKey(), e.getValue());
            }
            inVC = false;
            List<Msg> replay = new ArrayList<>();
            for (Msg m : future) if (m.view == v) replay.add(m);
            future.removeIf(m -> m.view <= v);
            for (Msg m : replay) {
                switch (m.t) {
                    case PRE_PREPARE -> onPrePrepare(m);
                    case PREPARE -> onPrepare(m);
                    case COMMIT -> onCommit(m);
                    default -> {
                    }
                }
            }
            if (isPrimary()) assignPending();
            else startTimerIfNeeded();
        }
    }

    static long key(int v, int seq) {
        return ((long) v << 32) | (seq & 0xffffffffL);
    }

    static int seqOf(String k) {
        return Integer.parseInt(k.split("\\|")[1]);
    }

    static int client(String req) {
        return Integer.parseInt(req.substring(1, req.indexOf('#')));
    }

    static int ts(String req) {
        return Integer.parseInt(req.substring(req.indexOf('#') + 1, req.indexOf(':')));
    }

    static long amount(String req) {
        return Long.parseLong(req.substring(req.indexOf(":+") + 2));
    }

    // ------------------------------------------------------------------ laço
    void run(long untilUs) {
        while (!q.isEmpty()) {
            Ev e = q.peek();
            if (e.at > untilUs) break;
            q.poll();
            now = e.at;
            if (e.msg != null) {
                Msg m = e.msg;
                if (m.to <= -100) clients.get(-100 - m.to).onReply(m);
                else r[m.to].receive(m);
            } else if (e.kind == 9) {
                clients.get(-100 - e.node).next();
            } else if (e.kind == 1) {
                r[e.node].onTimer(e.token, e.req);
            } else if (e.kind == 2) {
                r[e.node].onVcTimer(e.token, Integer.parseInt(e.req));
            }
            if (allDone()) break;
        }
    }

    /** Soma, por réplica, do tempo passado em troca de visão (fora do caso normal). */
    long vcTimeUs() {
        long t = 0;
        for (Replica x : r) t += x.vcTimeUs + (x.inVC && x.alive() ? now - x.vcSinceUs : 0);
        return t;
    }

    boolean allDone() {
        if (clients.isEmpty()) return false;
        for (Client c : clients) if (c.done < c.total) return false;
        return true;
    }

    int completed() {
        int s = 0;
        for (Client c : clients) s += c.done;
        return s;
    }
}
