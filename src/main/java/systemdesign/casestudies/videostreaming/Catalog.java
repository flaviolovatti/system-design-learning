package systemdesign.casestudies.videostreaming;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Catálogo de vídeos com popularidade de cauda longa (Zipf) e caches de CDN na frente da origem.
 *
 * Premissas declaradas: 100 mil vídeos, popularidade Zipf com expoente 0,9, todos do mesmo tamanho
 * (o cache conta vídeos, não bytes), usuários espalhados igualmente por 10 PoPs.
 */
final class Catalog {

    final int videos;
    final double[] cdf;
    final Random rnd;

    Catalog(int videos, double s, long seed) {
        this.videos = videos;
        this.rnd = new Random(seed);
        cdf = new double[videos];
        double sum = 0;
        for (int i = 0; i < videos; i++) sum += 1 / Math.pow(i + 1, s);
        double acc = 0;
        for (int i = 0; i < videos; i++) {
            acc += 1 / Math.pow(i + 1, s) / sum;
            cdf[i] = acc;
        }
    }

    /** Sorteia um vídeo (0 = o mais popular). */
    int next() {
        double u = rnd.nextDouble();
        int lo = 0, hi = videos - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Fração das visualizações que vai para os {@code k} vídeos mais populares. */
    double topShare(int k) {
        return cdf[Math.min(k, videos) - 1];
    }

    /** Cache LRU de capacidade fixa (em vídeos). */
    static final class Lru {
        private final int cap;
        private final LinkedHashMap<Integer, Boolean> map;
        long hits, misses;

        Lru(int cap) {
            this.cap = cap;
            this.map = new LinkedHashMap<>(cap * 2, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> e) {
                    return size() > Lru.this.cap;
                }
            };
        }

        /** true se já estava no cache. */
        boolean get(int key) {
            if (map.get(key) != null) { hits++; return true; }
            misses++;
            map.put(key, Boolean.TRUE);
            return false;
        }

        void prefill(int k) {
            for (int i = k - 1; i >= 0; i--) map.put(i, Boolean.TRUE);
        }

        double hitRatio() {
            return (double) hits / (hits + misses);
        }
    }
}
