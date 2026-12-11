package systemdesign.partitioning.raft;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Um cluster Raft na rede simulada, com um VERIFICADOR DE SEGURANÇA ligado o tempo todo.
 *
 * As garantias do artigo, checadas a cada evento:
 *   Election Safety       no máximo um líder por termo
 *   State Machine Safety  se um nó aplicou o comando X no índice i, nenhum nó aplica outro comando em i
 *   Log Matching          (checada sob demanda) se dois logs têm a mesma entrada (índice, termo),
 *                         tudo antes dela é idêntico
 */
final class Cluster implements RaftNode.Observer {

    final Network net;
    final Map<String, RaftNode> nodes = new LinkedHashMap<>();
    final List<String> violations = new ArrayList<>();
    private final Map<Long, String> leaderOfTerm = new HashMap<>();
    private final Map<Integer, RaftNode.Entry> appliedAt = new HashMap<>();
    private final Consumer<String> events;
    int leaderElections;

    Cluster(List<String> ids, RaftNode.Config cfg, long seed, Consumer<String> events) {
        this.net = new Network(new Random(seed));
        this.events = events;
        for (String id : ids) nodes.put(id, new RaftNode(id, ids, net, cfg, this));
        nodes.values().forEach(RaftNode::start);
    }

    static RaftNode.Config defaultConfig() {
        return new RaftNode.Config(150, 300, 50);
    }

    // ---------------------------------------------------------------- Observer

    @Override
    public void becameLeader(RaftNode n) {
        leaderElections++;
        String prev = leaderOfTerm.putIfAbsent(n.term(), n.id());
        if (prev != null && !prev.equals(n.id())) {
            violations.add("Election Safety: dois líderes no termo " + n.term() + ": " + prev + " e " + n.id());
        }
    }

    @Override
    public void applied(RaftNode n, int index, RaftNode.Entry e) {
        RaftNode.Entry prev = appliedAt.putIfAbsent(index, e);
        if (prev != null && !prev.equals(e)) {
            violations.add("State Machine Safety: índice " + index + " aplicado como " + prev + " e como " + e + " (" + n.id() + ")");
        }
    }

    @Override
    public void event(RaftNode n, String text) {
        events.accept(String.format("t=%,6.0f ms  %s  %s", net.now(), n.id(), text));
    }

    // ---------------------------------------------------------------- controle

    void run(double ms) {
        net.runUntil(net.now() + ms);
    }

    /** O líder de maior termo entre os nós de pé (pode existir um líder velho isolado). */
    RaftNode leader() {
        RaftNode best = null;
        for (RaftNode n : nodes.values()) {
            if (n.isUp() && n.role() == RaftNode.Role.LEADER && (best == null || n.term() > best.term())) best = n;
        }
        return best;
    }

    /** Roda em passos de 5 ms até haver líder; devolve o instante, ou -1. */
    double awaitLeader(double maxMs) {
        double end = net.now() + maxMs;
        while (net.now() < end) {
            if (leader() != null) return net.now();
            run(5);
        }
        return leader() != null ? net.now() : -1;
    }

    int submit(String command) {
        RaftNode l = leader();
        return l == null ? -1 : l.submit(command);
    }

    RaftNode node(String id) {
        return nodes.get(id);
    }

    List<String> checkLogMatching() {
        List<String> problems = new ArrayList<>();
        List<RaftNode> all = new ArrayList<>(nodes.values());
        for (int a = 0; a < all.size(); a++) {
            for (int b = a + 1; b < all.size(); b++) {
                List<RaftNode.Entry> la = all.get(a).log(), lb = all.get(b).log();
                int lastSame = 0;
                for (int i = Math.min(la.size(), lb.size()); i >= 1; i--) {
                    if (la.get(i - 1).term() == lb.get(i - 1).term()) { lastSame = i; break; }
                }
                for (int i = 1; i <= lastSame; i++) {
                    if (!la.get(i - 1).equals(lb.get(i - 1))) {
                        problems.add("Log Matching: " + all.get(a).id() + " e " + all.get(b).id() + " divergem no índice " + i);
                        break;
                    }
                }
            }
        }
        return problems;
    }

    String describe() {
        StringBuilder sb = new StringBuilder();
        for (RaftNode n : nodes.values()) {
            String role = !n.isUp() ? "fora" : switch (n.role()) {
                case LEADER -> "LÍDER";
                case CANDIDATE -> "candidato";
                case FOLLOWER -> "follower";
            };
            sb.append(String.format("    %s %-9s termo %d · commit %2d · log %s%n", n.id(), role, n.term(), n.commitIndex(), n.log()));
        }
        return sb.toString();
    }
}
