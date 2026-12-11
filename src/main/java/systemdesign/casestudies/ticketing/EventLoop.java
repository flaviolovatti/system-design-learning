package systemdesign.casestudies.ticketing;

import java.util.PriorityQueue;

/**
 * Relógio simulado em milissegundos (eventos discretos). Tudo nesta demo é determinístico para uma semente:
 * nada de threads nem de sleep, então as corridas entre compradores acontecem sempre do mesmo jeito.
 */
final class EventLoop {

    private record Event(double time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>(
            (a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private long seq;
    double now;

    void at(double timeMs, Runnable action) {
        queue.add(new Event(timeMs, seq++, action));
    }

    void after(double delayMs, Runnable action) {
        at(now + delayMs, action);
    }

    void run() {
        while (!queue.isEmpty()) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
    }

    void runUntil(double t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = t;
    }
}
