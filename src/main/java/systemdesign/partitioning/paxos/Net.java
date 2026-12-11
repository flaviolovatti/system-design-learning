package systemdesign.partitioning.paxos;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;

/**
 * Rede e relógio simulados (eventos discretos, determinístico para uma semente).
 *
 *  - Cada mensagem leva {@code baseLatencyMs} + uma parcela exponencial de média {@code jitterMs}.
 *  - Mensagens podem se perder ({@code drop}) e chegar fora de ordem (latências diferentes).
 *  - Um nó fora do ar não manda nem recebe nada. O estado dos acceptors é durável: sobrevive ao crash.
 */
final class Net {

    private record Event(double time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>(
            (a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    final Random rng;
    private final Set<String> down = new HashSet<>();
    final List<String> trace = new ArrayList<>();
    boolean tracing;
    double baseLatencyMs = 5, jitterMs = 3, drop;
    double now;
    long messages;
    private long seq;

    Net(long seed) {
        this.rng = new Random(seed);
    }

    void after(double delayMs, Runnable r) {
        queue.add(new Event(now + delayMs, seq++, r));
    }

    void send(String from, String to, String what, Runnable onDeliver) {
        if (isDown(from)) return;
        messages++;
        if (rng.nextDouble() < drop) {
            log(from + " → " + to + ": " + what + "  (perdida)");
            return;
        }
        double lat = baseLatencyMs - jitterMs * Math.log(1 - rng.nextDouble());
        after(lat, () -> {
            if (isDown(to)) return;
            log(from + " → " + to + ": " + what);
            onDeliver.run();
        });
    }

    boolean isDown(String name) {
        return down.contains(name);
    }

    void setDown(String name, boolean value) {
        if (value) down.add(name); else down.remove(name);
    }

    void log(String s) {
        if (tracing) trace.add(String.format("t=%6.1f ms  %s", now, s));
    }

    void runUntil(double t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = Math.max(now, t);
    }
}
