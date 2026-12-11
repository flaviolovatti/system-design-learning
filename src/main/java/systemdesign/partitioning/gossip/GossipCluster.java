package systemdesign.partitioning.gossip;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.TreeMap;

/**
 * Cluster com rede e relógio simulados (eventos discretos, determinístico para uma semente).
 *
 *  - Cada nó faz gossip a cada 1 s (com fase aleatória, para não sincronizarem) com um par aleatório:
 *    manda o seu digest e recebe o do par de volta (push-pull, como o SYN/ACK do Cassandra).
 *  - Mensagens levam 2 a 20 ms e podem se perder: {@code loss} para todos e {@code extraLoss} por nó.
 *  - A cada 100 ms, cada nó roda o detector de falhas sobre cada membro que conhece.
 *  - Falhas injetáveis: crash (o nó para de vez), pausa (GC: o nó congela e as mensagens ficam na fila
 *    até ele voltar) e partição (grupos que não se falam).
 */
final class GossipCluster {

    static final long GOSSIP_MS = 1000, CHECK_MS = 100;
    /** Amostra inicial da janela do detector (o Cassandra usa 2 s). */
    static final long INITIAL_INTERVAL_MS = 2000;

    /** "O nó {@code observer} passou a considerar {@code target} DOWN no instante {@code at}." */
    record Suspicion(int observer, int target, long at, boolean targetAlive) {
    }

    private record Event(long time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>((a, b) -> a.time != b.time ? Long.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private final Random rng;
    private final FailureDetector detector;
    final Map<Integer, GossipNode> nodes = new TreeMap<>();
    private final Map<Integer, Integer> group = new HashMap<>();
    final Map<Integer, Double> extraLoss = new HashMap<>();
    final List<Suspicion> suspicions = new ArrayList<>();
    final List<Suspicion> recoveries = new ArrayList<>();
    double loss;
    long now, messages;
    private long seq;

    GossipCluster(FailureDetector detector, long seed) {
        this.detector = detector;
        this.rng = new Random(seed);
    }

    /** n nós que já se conhecem (cluster estabelecido). */
    static GossipCluster established(int n, FailureDetector fd, long seed) {
        GossipCluster c = new GossipCluster(fd, seed);
        for (int i = 1; i <= n; i++) c.addNode(i);
        for (GossipNode a : c.nodes.values()) {
            for (GossipNode b : c.nodes.values()) if (a != b) a.merge(Map.of(b.id, 0L), 0, INITIAL_INTERVAL_MS);
        }
        return c;
    }

    /** Liga um nó que só conhece os {@code seeds} (como o seed_provider do Cassandra). */
    GossipNode addNode(int id, int... seeds) {
        GossipNode n = new GossipNode(id);
        nodes.put(id, n);
        group.put(id, 0);
        for (int s : seeds) n.merge(Map.of(s, 0L), now, INITIAL_INTERVAL_MS);
        at(now + rng.nextInt((int) GOSSIP_MS), () -> gossipTick(n));
        at(now + rng.nextInt((int) CHECK_MS), () -> checkTick(n));
        return n;
    }

    // ---------- falhas ----------

    void crashAt(long t, int id) {
        at(t, () -> nodes.get(id).up = false);
    }

    void pauseAt(long t, int id, long durationMs) {
        at(t, () -> nodes.get(id).pausedUntil = t + durationMs);
    }

    void partitionAt(long t, List<List<Integer>> groups) {
        at(t, () -> {
            for (int g = 0; g < groups.size(); g++) for (int id : groups.get(g)) group.put(id, g);
        });
    }

    void healAt(long t) {
        at(t, () -> group.replaceAll((k, v) -> 0));
    }

    // ---------- protocolo ----------

    private void gossipTick(GossipNode n) {
        if (!n.up) return;
        if (!n.pausedAt(now)) {
            n.heartbeat++;
            List<Integer> peers = n.knownPeers();
            if (!peers.isEmpty()) {
                int peer = peers.get(rng.nextInt(peers.size()));
                Map<Integer, Long> d = n.digest();
                send(n.id, peer, () -> {
                    GossipNode p = nodes.get(peer);
                    p.merge(d, now, INITIAL_INTERVAL_MS);                       // push
                    Map<Integer, Long> back = p.digest();
                    send(peer, n.id, () -> n.merge(back, now, INITIAL_INTERVAL_MS));   // pull
                });
            }
        }
        long next = Math.max(now + GOSSIP_MS, n.pausedUntil);
        at(next, () -> gossipTick(n));
    }

    private void checkTick(GossipNode n) {
        if (!n.up) return;
        if (!n.pausedAt(now)) {
            for (Map.Entry<Integer, GossipNode.Member> e : n.members.entrySet()) {
                GossipNode.Member m = e.getValue();
                boolean s = detector.suspect(m.window, now);
                if (s && !m.suspected) suspicions.add(new Suspicion(n.id, e.getKey(), now, nodes.get(e.getKey()).up));
                if (!s && m.suspected) recoveries.add(new Suspicion(n.id, e.getKey(), now, true));
                m.suspected = s;
            }
        }
        at(Math.max(now + CHECK_MS, n.pausedUntil), () -> checkTick(n));
    }

    private void send(int from, int to, Runnable onDeliver) {
        messages++;
        double p = loss + extraLoss.getOrDefault(from, 0.0) + extraLoss.getOrDefault(to, 0.0);
        if (rng.nextDouble() < p) return;
        long latency = 2 + rng.nextInt(19);
        at(now + latency, () -> deliver(from, to, onDeliver));
    }

    private void deliver(int from, int to, Runnable onDeliver) {
        GossipNode target = nodes.get(to);
        if (!target.up || !group.get(from).equals(group.get(to))) return;
        if (target.pausedAt(now)) {                 // congelado: a mensagem espera no buffer do socket
            at(target.pausedUntil, () -> deliver(from, to, onDeliver));
            return;
        }
        onDeliver.run();
    }

    // ---------- relógio ----------

    void at(long t, Runnable r) {
        queue.add(new Event(t, seq++, r));
    }

    void runUntil(long t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = t;
    }

    /** Agenda amostras do nível de suspeita que {@code observer} tem de {@code target}. */
    List<double[]> traceLevel(int observer, int target, long from, long to, long step) {
        List<double[]> out = new ArrayList<>();
        for (long t = from; t <= to; t += step) {
            long tt = t;
            at(t, () -> {
                GossipNode.Member m = nodes.get(observer).members.get(target);
                out.add(new double[]{tt, m == null ? 0 : detector.level(m.window, tt), m == null ? 0 : m.window.mean()});
            });
        }
        return out;
    }

    // ---------- consultas ----------

    /** Quantos nós vivos consideram {@code target} DOWN agora. */
    long suspectedBy(int target) {
        return nodes.values().stream().filter(n -> n.up && n.id != target)
                .filter(n -> n.members.containsKey(target) && n.members.get(target).suspected).count();
    }

    long falsePositives() {
        return suspicions.stream().filter(Suspicion::targetAlive).count();
    }

    Random rng() {
        return rng;
    }
}
