package systemdesign.partitioning.raft;

import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Rede e relógio simulados (eventos discretos). Tudo é determinístico para uma semente.
 *
 *  - Cada mensagem leva 5 ms + exponencial de média 3 ms.
 *  - Mensagens podem ser perdidas ({@code dropRate}).
 *  - Partição: nós em grupos diferentes não se falam. Nó fora (crash) não recebe nada.
 *    A alcançabilidade é verificada no envio E na entrega (a partição pode acontecer no caminho).
 *
 * Sem threads: o Raft roda num laço de eventos, então os cenários são reproduzíveis e o
 * verificador de segurança pode inspecionar o estado de todos os nós a qualquer momento.
 */
final class Network {

    private record Event(double time, long seq, Runnable action) implements Comparable<Event> {
        public int compareTo(Event o) {
            int c = Double.compare(time, o.time);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>();
    private final Random rng;
    private final Map<String, Integer> group = new HashMap<>();
    private final Map<String, Boolean> up = new HashMap<>();
    private final Map<String, Consumer<Object>> handlers = new HashMap<>();
    private double now;
    private long seq;
    double dropRate = 0;
    long sent, delivered;

    Network(Random rng) {
        this.rng = rng;
    }

    void register(String id, Consumer<Object> handler) {
        handlers.put(id, handler);
        group.put(id, 0);
        up.put(id, true);
    }

    double now() {
        return now;
    }

    Random rng() {
        return rng;
    }

    /** Agenda uma ação daqui a {@code delayMs}. */
    void schedule(double delayMs, Runnable action) {
        queue.add(new Event(now + delayMs, seq++, action));
    }

    void send(String from, String to, Object message) {
        sent++;
        if (!reachable(from, to) || rng.nextDouble() < dropRate) return;
        double delay = 5 + -3 * Math.log(1 - rng.nextDouble());
        schedule(delay, () -> {
            if (reachable(from, to)) {                       // a partição pode ter acontecido no caminho
                delivered++;
                handlers.get(to).accept(message);
            }
        });
    }

    boolean reachable(String a, String b) {
        return up.get(a) && up.get(b) && group.get(a).equals(group.get(b));
    }

    void setUp(String id, boolean isUp) {
        up.put(id, isUp);
    }

    boolean isUp(String id) {
        return up.get(id);
    }

    /** Separa os nós em grupos que não se falam. */
    @SafeVarargs
    final void partition(Set<String>... groups) {
        for (int g = 0; g < groups.length; g++) for (String id : groups[g]) group.put(id, g);
    }

    void heal() {
        group.replaceAll((k, v) -> 0);
    }

    /** Processa eventos até o instante {@code untilMs}. */
    void runUntil(double untilMs) {
        while (!queue.isEmpty() && queue.peek().time <= untilMs) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = Math.max(now, untilMs);
    }
}
