package systemdesign.partitioning.actors;

import java.util.Arrays;

/** Percentis de uma lista de latências (µs). */
final class Stats {
    private long[] v = new long[64];
    private int n;

    void add(long x) {
        if (n == v.length) v = Arrays.copyOf(v, n * 2);
        v[n++] = x;
    }

    int count() {
        return n;
    }

    long pct(double p) {
        if (n == 0) return 0;
        long[] s = Arrays.copyOf(v, n);
        Arrays.sort(s);
        int i = (int) Math.ceil(p / 100.0 * n) - 1;
        return s[Math.max(0, Math.min(n - 1, i))];
    }

    long max() {
        return pct(100);
    }
}
