package systemdesign.caching.invalidation;

import java.util.PriorityQueue;
import java.util.Random;

/** Simulação de eventos discretos mínima: relógio em milissegundos, fila de eventos e um RNG com semente. */
final class Sim {

    private record Ev(double t, long seq, Runnable r) {
    }

    private final PriorityQueue<Ev> queue = new PriorityQueue<>(
            (a, b) -> a.t != b.t ? Double.compare(a.t, b.t) : Long.compare(a.seq, b.seq));
    private long seq;
    double now;
    final Random rnd;

    Sim(long seed) {
        rnd = new Random(seed);
    }

    void at(double t, Runnable r) {
        queue.add(new Ev(t, seq++, r));
    }

    void after(double delay, Runnable r) {
        at(now + delay, r);
    }

    void run(double until) {
        while (!queue.isEmpty() && queue.peek().t <= until) {
            Ev e = queue.poll();
            now = e.t;
            e.r.run();
        }
        now = until;
    }

    /** Amostra exponencial com a média dada. */
    double exp(double mean) {
        return -mean * Math.log(1 - rnd.nextDouble());
    }
}
