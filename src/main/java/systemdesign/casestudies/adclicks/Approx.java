package systemdesign.casestudies.adclicks;

import systemdesign.storage.sketches.CountMinSketch;
import systemdesign.storage.sketches.HyperLogLog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Contagem aproximada para o painel (exemplo 23) contra a contagem exata da cobrança.
 * Chave do painel: (anúncio, minuto). Usuários únicos do anúncio viral com HyperLogLog.
 */
final class Approx {

    /** Premissa declarada: uma entrada HashMap&lt;String, Long&gt; na JVM custa ~100 bytes. */
    static final int BYTES_PER_ENTRY = 100;

    record Cms(double epsilon, long bytes, double topRelErr, double tailRelErr, long maxAbsErr, long tailOverHalf, long tailKeys) {
    }

    record Hll(int precision, long bytes, double estimate, long exact, double relErr) {
    }

    private Approx() {
    }

    static Map<String, Long> exact(List<Click> events) {
        Map<String, Long> m = new HashMap<>();
        for (Click c : events) m.merge(c.adKey() + "@" + c.minute(), 1L, Long::sum);
        return m;
    }

    static Cms cms(List<Click> events, Map<String, Long> exact, double epsilon) {
        CountMinSketch s = CountMinSketch.forError(epsilon, 0.01, true);
        for (Click c : events) s.add(c.adKey() + "@" + c.minute(), 1);
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(exact.entrySet());
        sorted.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        double top = 0;
        int topN = 50;
        for (int i = 0; i < topN; i++) {
            var e = sorted.get(i);
            top += (double) (s.estimate(e.getKey()) - e.getValue()) / e.getValue();
        }
        double tail = 0;
        long tailKeys = 0, overHalf = 0, maxAbs = 0;
        for (var e : sorted) {
            long err = s.estimate(e.getKey()) - e.getValue();
            maxAbs = Math.max(maxAbs, err);
            if (e.getValue() <= 5) {
                tail += (double) err / e.getValue();
                tailKeys++;
                if (err > e.getValue() / 2.0) overHalf++;
            }
        }
        return new Cms(epsilon, s.sizeInBytes(), top / topN, tailKeys == 0 ? 0 : tail / tailKeys, maxAbs, overHalf, tailKeys);
    }

    static Hll hll(List<Click> events, int precision) {
        HyperLogLog h = new HyperLogLog(precision);
        Set<Integer> users = new HashSet<>();
        for (Click c : events) {
            if (c.ad() != 0) continue;
            h.add(Integer.toString(c.user()));
            users.add(c.user());
        }
        double est = h.estimate();
        return new Hll(precision, h.sizeInBytes(), est, users.size(), (est - users.size()) / users.size());
    }
}
