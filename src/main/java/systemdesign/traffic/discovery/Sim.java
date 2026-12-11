package systemdesign.traffic.discovery;

import java.util.PriorityQueue;
import java.util.Random;

/**
 * Relógio simulado (eventos discretos, em milissegundos), determinístico para uma semente.
 * Os cenários do service discovery acontecem em minutos de tempo simulado e rodam em milissegundos de verdade.
 */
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

    void at(double t, Runnable r) {
        queue.add(new Event(Math.max(t, now), seq++, r));
    }

    void after(double delayMs, Runnable r) {
        at(now + delayMs, r);
    }

    /** Repete {@code r} a cada {@code periodMs}, começando em {@code firstAt}, até {@code until}. */
    void every(double firstAt, double periodMs, double until, Runnable r) {
        at(firstAt, new Runnable() {
            public void run() {
                if (now > until) return;
                r.run();
                after(periodMs, this);
            }
        });
    }

    void runUntil(double t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = t;
    }

    double exp(double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }

    double uniform(double lo, double hi) {
        return lo + (hi - lo) * rng.nextDouble();
    }
}
