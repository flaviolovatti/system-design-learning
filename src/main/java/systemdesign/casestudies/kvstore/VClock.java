package systemdesign.casestudies.kvstore;

import java.util.Map;
import java.util.TreeMap;

/**
 * Vector clock: um contador por nó coordenador (exemplo 10).
 * Compara duas versões: uma descende da outra, são iguais, ou são CONCORRENTES (irmãs).
 */
final class VClock {

    enum Order { BEFORE, AFTER, EQUAL, CONCURRENT }

    final Map<String, Long> counters;

    VClock() {
        this(new TreeMap<>());
    }

    private VClock(Map<String, Long> c) {
        this.counters = c;
    }

    long get(String node) {
        return counters.getOrDefault(node, 0L);
    }

    VClock with(String node, long counter) {
        TreeMap<String, Long> c = new TreeMap<>(counters);
        c.merge(node, counter, Math::max);
        return new VClock(c);
    }

    static VClock merge(Iterable<VClock> clocks) {
        TreeMap<String, Long> c = new TreeMap<>();
        for (VClock v : clocks) v.counters.forEach((k, n) -> c.merge(k, n, Math::max));
        return new VClock(c);
    }

    Order compare(VClock o) {
        boolean less = false, greater = false;
        java.util.Set<String> keys = new java.util.TreeSet<>(counters.keySet());
        keys.addAll(o.counters.keySet());
        for (String k : keys) {
            long a = counters.getOrDefault(k, 0L), b = o.counters.getOrDefault(k, 0L);
            if (a < b) less = true;
            if (a > b) greater = true;
        }
        if (less && greater) return Order.CONCURRENT;
        if (less) return Order.BEFORE;
        if (greater) return Order.AFTER;
        return Order.EQUAL;
    }

    @Override
    public String toString() {
        return counters.toString();
    }
}
