package systemdesign.partitioning.coordination;

import java.util.PriorityQueue;

/**
 * Relógio simulado com fila de eventos (eventos discretos). Determinístico: dois eventos no mesmo
 * instante rodam na ordem em que foram agendados.
 */
final class Clock {

    private record Event(long time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>(
            (a, b) -> a.time != b.time ? Long.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private long now;
    private long seq;

    long now() {
        return now;
    }

    void at(long t, Runnable r) {
        queue.add(new Event(Math.max(t, now), seq++, r));
    }

    void after(long delayMs, Runnable r) {
        at(now + delayMs, r);
    }

    void runUntil(long t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = Math.max(now, t);
    }
}
