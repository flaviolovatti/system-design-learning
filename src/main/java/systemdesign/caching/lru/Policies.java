package systemdesign.caching.lru;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * Políticas de substituição (quem sai quando o cache enche) e geradores de carga,
 * para comparar a TAXA DE ACERTO (hit ratio) em cargas diferentes.
 *
 *   LRU     sai quem foi usado há mais tempo        bom quando o passado recente prevê o futuro
 *   FIFO    sai quem entrou há mais tempo           ignora o uso; mais simples e mais barato
 *   LFU     sai quem foi usado menos vezes          resiste a varreduras; demora a esquecer
 *   ÓTIMO   sai quem vai demorar mais a ser usado   (Belady) precisa conhecer o futuro: é o teto teórico
 */
final class Policies {

    interface Policy {
        /** Acessa a chave; devolve true se foi hit. Em miss, a chave entra no cache. */
        boolean access(int key);

        String name();
    }

    static Policy lru(int capacity) {
        LruCache<Integer, Boolean> c = new LruCache<>(capacity);
        return new Policy() {
            public boolean access(int key) {
                if (c.get(key) != null) return true;
                c.put(key, Boolean.TRUE);
                return false;
            }

            public String name() { return "LRU"; }
        };
    }

    static Policy fifo(int capacity) {
        Map<Integer, Boolean> m = new LinkedHashMap<>(16, 0.75f, false) {   // ordem de INSERÇÃO
            protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> e) { return size() > capacity; }
        };
        return new Policy() {
            public boolean access(int key) {
                if (m.containsKey(key)) return true;                         // acesso NÃO muda a ordem
                m.put(key, Boolean.TRUE);
                return false;
            }

            public String name() { return "FIFO"; }
        };
    }

    /** LFU simples: contagem de usos; empate → sai o mais antigo. Sem envelhecimento. */
    static Policy lfu(int capacity) {
        record Entry(int key, long freq, long tick) {}
        Map<Integer, Entry> entries = new HashMap<>();
        TreeSet<Entry> order = new TreeSet<>((a, b) -> a.freq != b.freq ? Long.compare(a.freq, b.freq)
                : a.tick != b.tick ? Long.compare(a.tick, b.tick) : Integer.compare(a.key, b.key));
        long[] clock = {0};
        return new Policy() {
            public boolean access(int key) {
                clock[0]++;
                Entry e = entries.get(key);
                if (e != null) {
                    order.remove(e);
                    Entry up = new Entry(key, e.freq + 1, clock[0]);
                    entries.put(key, up);
                    order.add(up);
                    return true;
                }
                if (entries.size() >= capacity) entries.remove(order.pollFirst().key);
                Entry fresh = new Entry(key, 1, clock[0]);
                entries.put(key, fresh);
                order.add(fresh);
                return false;
            }

            public String name() { return "LFU"; }
        };
    }

    /** Belady: conhecendo a sequência inteira, tira sempre quem vai voltar mais tarde (ou nunca). */
    static double optimalHitRatio(int[] trace, int capacity) {
        return optimalHitRatio(trace, capacity, k -> true);
    }

    /** Taxa de acerto do ótimo contando só os acessos às chaves que passam em {@code counted}. */
    static double optimalHitRatio(int[] trace, int capacity, java.util.function.IntPredicate counted) {
        int n = trace.length;
        int[] nextUse = new int[n];
        Map<Integer, Integer> last = new HashMap<>();
        for (int i = n - 1; i >= 0; i--) {
            nextUse[i] = last.getOrDefault(trace[i], Integer.MAX_VALUE);
            last.put(trace[i], i);
        }
        Set<Integer> cached = new HashSet<>();
        TreeSet<long[]> byNext = new TreeSet<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        Map<Integer, long[]> handle = new HashMap<>();
        long hits = 0, total = 0;
        for (int i = 0; i < n; i++) {
            int k = trace[i];
            boolean count = counted.test(k);
            if (count) total++;
            if (cached.contains(k)) {
                if (count) hits++;
                byNext.remove(handle.get(k));
            } else {
                if (cached.size() >= capacity) {
                    long[] victim = byNext.pollLast();               // o que volta mais tarde
                    cached.remove((int) victim[1]);
                    handle.remove((int) victim[1]);
                }
                cached.add(k);
            }
            long[] h = {nextUse[i], k};
            handle.put(k, h);
            byNext.add(h);
        }
        return (double) hits / total;
    }

    static double hitRatio(Policy p, int[] trace) {
        return hitRatio(p, trace, k -> true);
    }

    /** Taxa de acerto contando só os acessos às chaves que passam em {@code counted} (todas entram no cache). */
    static double hitRatio(Policy p, int[] trace, java.util.function.IntPredicate counted) {
        long hits = 0, total = 0;
        for (int k : trace) {
            boolean hit = p.access(k);
            if (counted.test(k)) {
                total++;
                if (hit) hits++;
            }
        }
        return (double) hits / total;
    }

    // ---------------------------------------------------------------- cargas

    /** Zipf: poucas chaves recebem a maior parte dos acessos (perfil típico de web, catálogo, redes sociais). */
    static int[] zipf(int keys, double s, int length, long seed) {
        double[] cdf = new double[keys];
        double sum = 0;
        for (int k = 0; k < keys; k++) cdf[k] = sum += 1 / Math.pow(k + 1, s);
        for (int k = 0; k < keys; k++) cdf[k] /= sum;
        Random rng = new Random(seed);
        int[] out = new int[length];
        for (int i = 0; i < length; i++) {
            int idx = Arrays.binarySearch(cdf, rng.nextDouble());
            out[i] = idx >= 0 ? idx : -idx - 1;
        }
        return out;
    }

    /** Zipf com uma varredura de chaves frias no meio, a cada {@code every} acessos (ex.: job de relatório). */
    static int[] zipfWithScans(int keys, int length, int every, int scanSize, long seed) {
        int[] base = zipf(keys, 1.0, length, seed);
        int scans = length / every;
        int[] out = new int[length + scans * scanSize];
        int j = 0, cold = keys;
        for (int i = 0; i < length; i++) {
            out[j++] = base[i];
            if ((i + 1) % every == 0) for (int s = 0; s < scanSize; s++) out[j++] = cold++;   // chaves frias que nunca voltam
        }
        return out;
    }

    /** Laço: 0, 1, …, size−1, 0, 1, … — o pior caso do LRU quando size > capacidade. */
    static int[] loop(int size, int length) {
        int[] out = new int[length];
        for (int i = 0; i < length; i++) out[i] = i % size;
        return out;
    }
}
