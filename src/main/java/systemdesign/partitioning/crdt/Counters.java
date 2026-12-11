package systemdesign.partitioning.crdt;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Contadores: G-Counter (só cresce) e PN-Counter (sobe e desce). */
final class Counters {

    private Counters() {
    }

    /**
     * G-Counter: uma entrada POR RÉPLICA, e cada réplica só incrementa a sua.
     * valor = soma das entradas; merge = máximo de cada entrada.
     *
     * Por que funciona: a entrada de A só é escrita por A, então o maior valor visto é sempre o
     * mais recente dela. Máximo é comutativo, associativo e idempotente; receber o mesmo estado
     * duas vezes não conta nada a mais.
     */
    static final class GCounter implements Crdt<GCounter> {
        final Map<String, Long> counts = new TreeMap<>();

        void increment(String replica, long n) {
            if (n < 0) throw new IllegalArgumentException("G-Counter só cresce");
            counts.merge(replica, n, Long::sum);
        }

        long value() {
            return counts.values().stream().mapToLong(Long::longValue).sum();
        }

        public GCounter merge(GCounter other) {
            GCounter out = copy();
            other.counts.forEach((r, c) -> out.counts.merge(r, c, Math::max));
            return out;
        }

        public GCounter copy() {
            GCounter c = new GCounter();
            c.counts.putAll(counts);
            return c;
        }

        public int sizeBytes() {
            return counts.size() * 16;           // id da réplica (8) + contador (8)
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof GCounter g && g.counts.equals(counts);
        }

        @Override
        public int hashCode() {
            return counts.hashCode();
        }

        @Override
        public String toString() {
            return counts + " = " + value();
        }
    }

    /** PN-Counter: dois G-Counters, um para incrementos (P) e outro para decrementos (N). valor = P − N. */
    static final class PNCounter implements Crdt<PNCounter> {
        GCounter p = new GCounter(), n = new GCounter();

        void add(String replica, long delta) {
            if (delta >= 0) p.increment(replica, delta);
            else n.increment(replica, -delta);
        }

        long value() {
            return p.value() - n.value();
        }

        public PNCounter merge(PNCounter other) {
            PNCounter out = new PNCounter();
            out.p = p.merge(other.p);
            out.n = n.merge(other.n);
            return out;
        }

        public PNCounter copy() {
            PNCounter c = new PNCounter();
            c.p = p.copy();
            c.n = n.copy();
            return c;
        }

        public int sizeBytes() {
            return p.sizeBytes() + n.sizeBytes();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof PNCounter x && x.p.equals(p) && x.n.equals(n);
        }

        @Override
        public int hashCode() {
            return Objects.hash(p, n);
        }
    }
}
