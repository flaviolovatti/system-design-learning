package systemdesign.partitioning.replication;

import java.util.PriorityQueue;
import java.util.Random;

/**
 * Relógio simulado (eventos discretos), determinístico para uma semente.
 * Sem threads: os cenários são reproduzíveis e o estado de todas as réplicas pode ser inspecionado a qualquer instante.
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
        queue.add(new Event(t, seq++, r));
    }

    void after(double delayMs, Runnable r) {
        at(now + delayMs, r);
    }

    void runUntil(double t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = t;
    }

    /** Intervalo exponencial com a média dada (chegadas de Poisson). */
    double exp(double meanMs) {
        return -meanMs * Math.log(1 - rng.nextDouble());
    }
}
