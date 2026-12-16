package systemdesign.partitioning.chainreplication;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Chain replication com eventos discretos e relógio simulado (microssegundos).
 *
 * <p>Escritas entram no head, descem a cadeia e são confirmadas pelo tail, que responde ao cliente
 * e manda um ack cumulativo de volta. Cada nó guarda o "sent list": o que já repassou e ainda não
 * teve ack (seq entre lastAcked e lastApplied). Um mestre (no mundo real, um grupo Raft/ZooKeeper)
 * detecta a queda depois de {@code detectUs} e reconfigura a cadeia.
 *
 * <p>Leituras: {@link ReadMode#TAIL} (chain replication clássica) ou {@link ReadMode#CRAQ}
 * (qualquer nó; objeto sujo consulta a versão confirmada no tail).
 */
final class Chain {

    enum ReadMode { TAIL, CRAQ }

    record Options(long hopUs, long detectUs, long clientTimeoutUs, boolean resendSentList, boolean dedup,
                   long endUs) {
    }

    record Write(int seq, long req, String key, int value) {
    }

    final class Node {
        final String name;
        boolean up = true;
        int lastApplied, lastAcked;
        final TreeMap<Integer, Write> log = new TreeMap<>();
        final Map<Long, Integer> seqOfReq = new HashMap<>();
        final Map<String, Integer> lastSeqOfKey = new HashMap<>();

        Node(String name) {
            this.name = name;
        }

        boolean dirty(String key) {
            Integer s = lastSeqOfKey.get(key);
            return s != null && s > lastAcked;
        }

        /** Valor da chave na maior seq ≤ upTo (0 se nunca escrita). */
        int valueAt(String key, int upTo) {
            for (Write w : log.headMap(upTo, true).descendingMap().values())
                if (w.key.equals(key)) return w.value;
            return 0;
        }

        int latestValue(String key) {
            Integer s = lastSeqOfKey.get(key);
            return s == null ? 0 : log.get(s).value;
        }

        void apply(Write w) {
            if (w.seq != lastApplied + 1) gaps++;
            lastApplied = w.seq;
            log.put(w.seq, w);
            seqOfReq.putIfAbsent(w.req, w.seq);
            lastSeqOfKey.put(w.key, w.seq);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private record Ev(long at, long order, Runnable run) {
    }

    private final class Pending {
        final String key;
        final int value;
        final long first;
        boolean acked;
        long latency;

        Pending(String key, int value, long first) {
            this.key = key;
            this.value = value;
            this.first = first;
        }
    }

    final Options opt;
    final List<Node> all = new ArrayList<>();
    final List<Node> view = new ArrayList<>(); // visão do mestre: head primeiro, tail por último
    private final PriorityQueue<Ev> q = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at)
            : Long.compare(a.order, b.order));
    private long order, now, nextReq = 1;
    private final Map<Long, Pending> pending = new LinkedHashMap<>();
    private Consumer<String> trace;

    // contadores
    int gaps, retries, resent, dedupIgnored, readsIssued, readsOk, versionQueries;

    Chain(Options opt, String... names) {
        this.opt = opt;
        for (String n : names) {
            Node node = new Node(n);
            all.add(node);
            view.add(node);
        }
    }

    void trace(Consumer<String> t) {
        trace = t;
    }

    private void log(String msg) {
        if (trace != null) trace.accept(String.format("t=%5.1f ms  %s", now / 1000.0, msg));
    }

    Node node(String name) {
        for (Node n : all) if (n.name.equals(name)) return n;
        throw new IllegalArgumentException(name);
    }

    Node head() {
        return view.get(0);
    }

    Node tail() {
        return view.get(view.size() - 1);
    }

    private Node succ(Node n) {
        int i = view.indexOf(n);
        return i >= 0 && i + 1 < view.size() ? view.get(i + 1) : null;
    }

    private Node pred(Node n) {
        int i = view.indexOf(n);
        return i > 0 ? view.get(i - 1) : null;
    }

    private boolean isTail(Node n) {
        return tail() == n;
    }

    private void at(long t, Runnable r) {
        if (t <= opt.endUs) q.add(new Ev(t, order++, r));
    }

    /** Mensagem para um nó: chega depois de um salto; se o destino estiver fora, ela se perde. */
    private void send(Node to, Consumer<Node> handler) {
        at(now + opt.hopUs, () -> {
            if (to.up) handler.accept(to);
        });
    }

    void run() {
        while (!q.isEmpty()) {
            Ev e = q.poll();
            now = e.at;
            e.run.run();
        }
    }

    // ------------------------------------------------------------ escrita

    /** O cliente pede uma escrita no instante t. */
    long write(long t, String key, int value) {
        long req = nextReq++;
        at(t, () -> {
            pending.put(req, new Pending(key, value, now));
            attempt(req);
        });
        return req;
    }

    private void attempt(long req) {
        Pending p = pending.get(req);
        Node h = head();
        send(h, n -> onClientWrite(n, req, p.key, p.value));
        long sentAt = now;
        at(sentAt + opt.clientTimeoutUs, () -> {
            if (!p.acked) {
                retries++;
                log("cliente: sem resposta da req " + req + ", reenvia ao head atual (" + head() + ")");
                attempt(req);
            }
        });
    }

    private void onClientWrite(Node n, long req, String key, int value) {
        if (view.get(0) != n) return; // não é mais head
        if (opt.dedup && n.seqOfReq.containsKey(req)) {
            int s = n.seqOfReq.get(req);
            if (s <= n.lastAcked) {
                log(n + ": req " + req + " já confirmada (seq " + s + "), responde de novo");
                reply(req);
            } else dedupIgnored++;
            return;
        }
        Write w = new Write(n.lastApplied + 1, req, key, value);
        n.apply(w);
        log(n + " (head) aplica seq " + w.seq + " " + key + "=" + value + (isTail(n) ? "" : ", repassa ao " + succ(n)));
        afterApply(n, w);
    }

    private void afterApply(Node n, Write w) {
        if (isTail(n)) commit(n, w.seq);
        else {
            Node s = succ(n);
            send(s, x -> onForward(x, w));
        }
    }

    private void onForward(Node n, Write w) {
        if (w.seq <= n.lastApplied) return; // reenvio repetido
        n.apply(w);
        log(n + (isTail(n) ? " (tail)" : "") + " aplica seq " + w.seq + (isTail(n) ? "" : ", repassa ao " + succ(n)));
        afterApply(n, w);
    }

    private void commit(Node t, int seq) {
        int from = t.lastAcked;
        t.lastAcked = seq;
        for (Write w : t.log.subMap(from, false, seq, true).values()) reply(w.req);
        log(t + " (tail) confirma até seq " + seq + ": responde ao cliente e manda ack ao " + pred(t));
        Node p = pred(t);
        if (p != null) send(p, x -> onAck(x, seq));
    }

    private void onAck(Node n, int seq) {
        if (seq <= n.lastAcked) return;
        n.lastAcked = seq;
        log(n + " recebe ack até seq " + seq + " (sent list: " + (n.lastApplied - n.lastAcked) + ")");
        Node p = pred(n);
        if (p != null) send(p, x -> onAck(x, seq));
    }

    private void reply(long req) {
        at(now + opt.hopUs, () -> {
            Pending p = pending.get(req);
            if (p != null && !p.acked) {
                p.acked = true;
                p.latency = now - p.first;
                log("cliente recebe ok da req " + req + " (" + fmtMs(p.latency) + ")");
            }
        });
    }

    // ------------------------------------------------------------ leitura

    /** Leitura do cliente no instante t; o resultado vai para {@code out} (null se falhou). */
    void read(long t, String key, ReadMode mode, int nodeIndex, Consumer<Integer> out) {
        at(t, () -> {
            readsIssued++;
            Node target = mode == ReadMode.TAIL ? tail() : view.get(nodeIndex % view.size());
            send(target, n -> {
                if (mode == ReadMode.TAIL || isTail(n) || !n.dirty(key)) {
                    int v = isTail(n) ? n.valueAt(key, n.lastAcked) : n.latestValue(key);
                    readsOk++;
                    log(n + " responde leitura de " + key + " = " + v + (mode == ReadMode.CRAQ && !isTail(n) ? " (limpo, local)" : ""));
                    if (out != null) out.accept(v);
                } else {
                    versionQueries++;
                    Node tl = tail();
                    log(n + ": " + key + " está sujo (sent list " + (n.lastApplied - n.lastAcked) + "), pergunta a versão ao " + tl);
                    send(tl, tt -> {
                        int committed = tt.lastAcked;
                        send(n, back -> {
                            int v = back.valueAt(key, committed);
                            readsOk++;
                            log(back + " responde leitura de " + key + " = " + v + " (versão confirmada seq " + committed + ")");
                            if (out != null) out.accept(v);
                        });
                    });
                    // sem resposta do tail: a leitura falha (contada no fim)
                }
            });
        });
    }

    // ------------------------------------------------------------ falhas

    /** Derruba o nó em t; o mestre percebe em t + detectUs e reconfigura. */
    void crash(long t, String name) {
        Node n = node(name);
        at(t, () -> {
            n.up = false;
            log(n + " CAI");
        });
        at(t + opt.detectUs, () -> reconfigure(n));
    }

    private void reconfigure(Node dead) {
        Node p = pred(dead), s = succ(dead);
        view.remove(dead);
        if (p == null) {
            log("mestre: " + dead + " saiu; " + head() + " passa a ser o head");
        } else if (s == null) {
            Node t = tail();
            log("mestre: " + dead + " saiu; " + t + " passa a ser o tail e confirma o sent list (" + (t.lastApplied - t.lastAcked) + ")");
            if (t.lastApplied > t.lastAcked) commit(t, t.lastApplied);
        } else {
            log("mestre: " + dead + " saiu; " + p + " → " + s + (opt.resendSentList ? ", reenvio do que " + s + " não tem" : ", sem reenvio"));
            if (opt.resendSentList) {
                for (Write w : p.log.subMap(s.lastApplied, false, p.lastApplied, true).values()) {
                    resent++;
                    send(s, x -> onForward(x, w));
                }
            }
            int acked = s.lastAcked;
            send(p, x -> onAck(x, acked));
        }
    }

    // ------------------------------------------------------------ relatório

    record Report(int writes, int acked, int neverAcked, int ackedMissingAtTail, int duplicatesAtTail,
                  long p50Us, long maxUs, int retries, int resent, int gaps, int headThinksCommittedTailLacks,
                  boolean replicasEqual, boolean prefixOk) {
    }

    Report report() {
        Node t = tail();
        List<Long> lat = new ArrayList<>();
        int acked = 0, missing = 0;
        for (Map.Entry<Long, Pending> e : pending.entrySet()) {
            Pending p = e.getValue();
            if (p.acked) {
                acked++;
                lat.add(p.latency);
                if (!t.seqOfReq.containsKey(e.getKey())) missing++;
            }
        }
        Collections.sort(lat);
        Map<Long, Integer> count = new HashMap<>();
        for (Write w : t.log.values()) count.merge(w.req, 1, Integer::sum);
        int dups = 0;
        for (int c : count.values()) dups += c - 1;
        Node h = head();
        int lacks = 0;
        for (Write w : h.log.headMap(h.lastAcked, true).values()) if (!t.log.containsKey(w.seq)) lacks++;
        boolean equal = true;
        for (Node n : view) if (!n.log.keySet().equals(t.log.keySet())) equal = false;
        boolean prefix = true;
        for (int i = 0; i + 1 < view.size(); i++)
            if (!view.get(i).log.keySet().containsAll(view.get(i + 1).log.keySet())) prefix = false;
        return new Report(pending.size(), acked, pending.size() - acked, missing, dups,
                lat.isEmpty() ? 0 : lat.get(lat.size() / 2), lat.isEmpty() ? 0 : lat.get(lat.size() - 1),
                retries, resent, gaps, lacks, equal, prefix);
    }

    static String fmtMs(long us) {
        return String.format("%.1f ms", us / 1000.0);
    }
}
