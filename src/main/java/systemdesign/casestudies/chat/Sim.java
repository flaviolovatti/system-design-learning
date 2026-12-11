package systemdesign.casestudies.chat;

import java.util.PriorityQueue;
import java.util.Random;

/** Relógio simulado (eventos discretos, em ms). Determinístico para uma semente. */
final class Sim {

    private record Event(double time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>((a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    final Random rng;
    double now;
    private long seq;

    Sim(long seed) {
        this.rng = new Random(seed);
    }

    void after(double delayMs, Runnable r) {
        queue.add(new Event(now + delayMs, seq++, r));
    }

    void at(double t, Runnable r) {
        queue.add(new Event(t, seq++, r));
    }

    void runUntil(double t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = t;
    }

    void runAll() {
        runUntil(Double.MAX_VALUE / 2);
    }
}
