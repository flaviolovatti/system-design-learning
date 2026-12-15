package systemdesign.partitioning.raft;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Um nó Raft (eleição de líder + replicação de log), seguindo o artigo "In Search of an
 * Understandable Consensus Algorithm" (Ongaro e Ousterhout, 2014).
 *
 * TRÊS PAPÉIS
 *   FOLLOWER   só responde. Se não ouvir o líder por um tempo ALEATÓRIO (150–300 ms), vira candidato.
 *   CANDIDATE  incrementa o termo, vota em si e pede votos. Com a maioria, vira líder.
 *   LEADER     recebe os comandos dos clientes, põe no log e replica. Manda heartbeats a cada 50 ms.
 *
 * TERMO: um relógio lógico que só cresce. Toda mensagem leva o termo de quem enviou. Quem vê um
 * termo maior volta a ser FOLLOWER na hora: é assim que um líder antigo descobre que foi substituído.
 *
 * AS REGRAS QUE GARANTEM SEGURANÇA
 *   1. Um voto por termo (votedFor). Com maioria obrigatória, no máximo um líder por termo.
 *   2. Só vota em quem tem log pelo menos tão atualizado (último termo maior, ou igual e log maior).
 *      Isso garante que o novo líder tem todas as entradas já commitadas.
 *   3. AppendEntries leva (prevIndex, prevTerm). O follower só aceita se tiver essa entrada;
 *      se houver conflito, apaga dali para frente e copia do líder. Os logs convergem para o do líder.
 *   4. Uma entrada está COMMITADA quando o líder a replicou na maioria E ela é do termo atual.
 *      (Entradas de termos anteriores são commitadas indiretamente. Por isso o líder grava uma
 *      entrada "noop" assim que é eleito.)
 *
 * Persistentes (sobrevivem a crash): term, votedFor, log. Voláteis: o resto, inclusive o estado
 * da máquina de estados, que é reconstruído reaplicando o log commitado.
 */
final class RaftNode {

    enum Role { FOLLOWER, CANDIDATE, LEADER }

    record Entry(long term, String command) {
        public String toString() { return term + ":" + command; }
    }

    // ---------------------------------------------------------------- mensagens (RPCs)
    record RequestVote(long term, String candidate, int lastLogIndex, long lastLogTerm) {}

    record VoteReply(long term, String from, boolean granted) {}

    record AppendEntries(long term, String leader, int prevIndex, long prevTerm, List<Entry> entries, int leaderCommit) {}

    record AppendReply(long term, String from, boolean success, int matchIndex) {}

    record Config(double electionMinMs, double electionMaxMs, double heartbeatMs) {}

    /** Observador para o verificador de segurança e para os logs dos cenários. */
    interface Observer {
        void becameLeader(RaftNode n);

        void applied(RaftNode n, int index, Entry e);

        void event(RaftNode n, String text);
    }

    private final String id;
    private final List<String> peers;
    private final Network net;
    private final Config cfg;
    private final Observer obs;

    // persistentes
    private long term;
    private String votedFor;
    private final List<Entry> log = new ArrayList<>();        // índice 1-based: log.get(i - 1)

    // voláteis
    private Role role = Role.FOLLOWER;
    private String leaderId;
    private int commitIndex, lastApplied;
    private final Map<String, String> kv = new LinkedHashMap<>();
    private final Set<String> votes = new HashSet<>();
    private final Map<String, Integer> nextIndex = new HashMap<>(), matchIndex = new HashMap<>();
    private long timerGeneration;                              // invalida timers antigos

    RaftNode(String id, List<String> all, Network net, Config cfg, Observer obs) {
        this.id = id;
        this.peers = all.stream().filter(p -> !p.equals(id)).toList();
        this.net = net;
        this.cfg = cfg;
        this.obs = obs;
        net.register(id, this::receive);
    }

    void start() {
        resetElectionTimer();
    }

    // ---------------------------------------------------------------- eleição

    private void resetElectionTimer() {
        long gen = ++timerGeneration;
        double timeout = cfg.electionMinMs() + net.rng().nextDouble() * (cfg.electionMaxMs() - cfg.electionMinMs());
        net.schedule(timeout, () -> {
            if (gen == timerGeneration && net.isUp(id) && role != Role.LEADER) startElection();
        });
    }

    private void startElection() {
        role = Role.CANDIDATE;
        term++;
        votedFor = id;
        votes.clear();
        votes.add(id);
        leaderId = null;
        obs.event(this, "timeout → candidato no termo " + term);
        for (String p : peers) net.send(id, p, new RequestVote(term, id, lastIndex(), lastTerm()));
        resetElectionTimer();                                  // se ninguém ganhar, tenta de novo
    }

    private void onRequestVote(RequestVote m) {
        if (m.term() > term) stepDown(m.term());
        boolean logOk = m.lastLogTerm() > lastTerm() || (m.lastLogTerm() == lastTerm() && m.lastLogIndex() >= lastIndex());
        boolean grant = m.term() == term && (votedFor == null || votedFor.equals(m.candidate())) && logOk;
        if (grant) {
            votedFor = m.candidate();
            resetElectionTimer();                              // quem vota não concorre logo em seguida
        }
        net.send(id, m.candidate(), new VoteReply(term, id, grant));
    }

    private void onVoteReply(VoteReply m) {
        if (m.term() > term) { stepDown(m.term()); return; }
        if (role != Role.CANDIDATE || m.term() != term || !m.granted()) return;
        votes.add(m.from());
        if (votes.size() > (peers.size() + 1) / 2) becomeLeader();
    }

    private void becomeLeader() {
        role = Role.LEADER;
        leaderId = id;
        for (String p : peers) {
            nextIndex.put(p, lastIndex() + 1);
            matchIndex.put(p, 0);
        }
        obs.event(this, "eleito LÍDER do termo " + term + " com " + votes.size() + " votos " + votes);
        obs.becameLeader(this);
        log.add(new Entry(term, "noop"));                      // commita entradas de termos anteriores
        broadcastAppend();
        scheduleHeartbeat(term);
    }

    private void scheduleHeartbeat(long leaderTerm) {
        net.schedule(cfg.heartbeatMs(), () -> {
            if (net.isUp(id) && role == Role.LEADER && term == leaderTerm) {
                broadcastAppend();
                scheduleHeartbeat(leaderTerm);
            }
        });
    }

    private void stepDown(long newTerm) {
        if (role != Role.FOLLOWER) obs.event(this, "viu o termo " + newTerm + " → volta a ser follower");
        if (newTerm > term) {
            term = newTerm;
            votedFor = null;      // só pode esquecer o voto num termo NOVO; no mesmo termo, votaria duas vezes
        }
        role = Role.FOLLOWER;
        resetElectionTimer();
    }

    // ---------------------------------------------------------------- replicação

    /** Comando de um cliente. Só o líder aceita. Devolve o índice no log, ou -1. */
    int submit(String command) {
        if (role != Role.LEADER || !net.isUp(id)) return -1;
        log.add(new Entry(term, command));
        broadcastAppend();
        return lastIndex();
    }

    private void broadcastAppend() {
        for (String p : peers) sendAppend(p);
    }

    private void sendAppend(String p) {
        int next = nextIndex.get(p);
        int prev = next - 1;
        List<Entry> entries = new ArrayList<>(log.subList(next - 1, Math.min(log.size(), next - 1 + 50)));
        net.send(id, p, new AppendEntries(term, id, prev, termAt(prev), entries, commitIndex));
    }

    private void onAppendEntries(AppendEntries m) {
        if (m.term() < term) {                                 // líder de termo velho: recusa
            net.send(id, m.leader(), new AppendReply(term, id, false, 0));
            return;
        }
        if (m.term() > term || role != Role.FOLLOWER) stepDown(m.term());
        leaderId = m.leader();
        resetElectionTimer();                                  // ouviu o líder: não precisa de eleição

        if (m.prevIndex() > lastIndex() || termAt(m.prevIndex()) != m.prevTerm()) {   // regra 3: falta ou conflito
            net.send(id, m.leader(), new AppendReply(term, id, false, Math.min(m.prevIndex() - 1, lastIndex())));
            return;
        }
        int idx = m.prevIndex();
        for (Entry e : m.entries()) {
            idx++;
            if (idx <= lastIndex() && termAt(idx) != e.term()) {
                obs.event(this, "conflito no índice " + idx + ": apaga " + log.subList(idx - 1, log.size()));
                log.subList(idx - 1, log.size()).clear();      // apaga o divergente e tudo depois
            }
            if (idx > lastIndex()) log.add(e);
        }
        int lastNew = m.prevIndex() + m.entries().size();
        if (m.leaderCommit() > commitIndex) {
            commitIndex = Math.min(m.leaderCommit(), lastNew);
            apply();
        }
        net.send(id, m.leader(), new AppendReply(term, id, true, lastNew));
    }

    private void onAppendReply(AppendReply m) {
        if (m.term() > term) { stepDown(m.term()); return; }
        if (role != Role.LEADER || m.term() != term) return;
        if (m.success()) {
            matchIndex.merge(m.from(), m.matchIndex(), Math::max);
            nextIndex.put(m.from(), matchIndex.get(m.from()) + 1);
            advanceCommit();
        } else {
            nextIndex.put(m.from(), Math.max(1, Math.min(nextIndex.get(m.from()) - 1, m.matchIndex() + 1)));
            sendAppend(m.from());                              // volta e tenta mais cedo no log
        }
    }

    /** Regra 4: maior N com maioria em matchIndex ≥ N e log[N] do termo atual. */
    private void advanceCommit() {
        for (int n = lastIndex(); n > commitIndex; n--) {
            if (termAt(n) != term) break;
            int count = 1;
            for (int mi : matchIndex.values()) if (mi >= n) count++;
            if (count > (peers.size() + 1) / 2) {
                commitIndex = n;
                apply();
                break;
            }
        }
    }

    private void apply() {
        while (lastApplied < commitIndex) {
            lastApplied++;
            Entry e = log.get(lastApplied - 1);
            if (e.command().contains("=")) {
                String[] kvp = e.command().split("=", 2);
                kv.put(kvp[0], kvp[1]);
            }
            obs.applied(this, lastApplied, e);
        }
    }

    // ---------------------------------------------------------------- falhas

    void crash() {
        net.setUp(id, false);
        obs.event(this, "CAIU");
    }

    /** Volta: mantém term, votedFor e log (disco); perde o resto e reaplica o log. */
    void recover() {
        net.setUp(id, true);
        role = Role.FOLLOWER;
        leaderId = null;
        commitIndex = 0;
        lastApplied = 0;
        kv.clear();
        obs.event(this, "voltou como follower (termo " + term + ", log com " + log.size() + " entradas)");
        resetElectionTimer();
    }

    // ---------------------------------------------------------------- rede

    private void receive(Object m) {
        switch (m) {
            case RequestVote r -> onRequestVote(r);
            case VoteReply r -> onVoteReply(r);
            case AppendEntries a -> onAppendEntries(a);
            case AppendReply a -> onAppendReply(a);
            default -> throw new IllegalArgumentException("mensagem desconhecida: " + m);
        }
    }

    // ---------------------------------------------------------------- utilitários e leitura

    private int lastIndex() { return log.size(); }

    private long lastTerm() { return log.isEmpty() ? 0 : log.getLast().term(); }

    private long termAt(int index) { return index == 0 ? 0 : log.get(index - 1).term(); }

    String id() { return id; }

    Role role() { return role; }

    long term() { return term; }

    int commitIndex() { return commitIndex; }

    List<Entry> log() { return List.copyOf(log); }

    // cópia em ordem de inserção (Map.copyOf embaralha a ordem a cada execução da JVM)
    Map<String, String> state() { return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(kv)); }

    boolean isUp() { return net.isUp(id); }
}
