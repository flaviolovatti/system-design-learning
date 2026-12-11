package systemdesign.caching.tinylfu;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.PriorityQueue;

/** Políticas de substituição comparadas com o W-TinyLFU. Todas guardam só chaves (o valor não importa aqui). */
final class Policies {

    private Policies() {
    }

    interface Cache {
        /** Acessa a chave; devolve true se foi acerto. Num erro, a política decide se a chave entra. */
        boolean access(long key);

        String name();
    }

    /** LRU: sai o usado há mais tempo. Um scan grande expulsa tudo que era quente. */
    static final class Lru implements Cache {
        private final int capacity;
        private final LinkedHashMap<Long, Boolean> map;

        Lru(int capacity) {
            this.capacity = capacity;
            this.map = new LinkedHashMap<>(capacity * 2, 0.75f, true);
        }

        public boolean access(long key) {
            if (map.get(key) != null) return true;
            map.put(key, Boolean.TRUE);
            if (map.size() > capacity) {
                Iterator<Long> it = map.keySet().iterator();
                it.next();
                it.remove();
            }
            return false;
        }

        public String name() {
            return "LRU";
        }
    }

    /**
     * LFU clássico em O(1) (baldes por frequência). A contagem vive enquanto a chave está no cache e nunca
     * envelhece: uma chave muito acessada no passado fica presa mesmo depois de esfriar.
     */
    static final class Lfu implements Cache {
        private final int capacity;
        private final HashMap<Long, Integer> freq = new HashMap<>();
        private final HashMap<Integer, LinkedHashSet<Long>> buckets = new HashMap<>();
        private int minFreq;

        Lfu(int capacity) {
            this.capacity = capacity;
        }

        public boolean access(long key) {
            Integer f = freq.get(key);
            if (f != null) {
                bucket(f).remove(key);
                if (f == minFreq && bucket(f).isEmpty()) minFreq = f + 1;
                freq.put(key, f + 1);
                bucket(f + 1).add(key);
                return true;
            }
            if (freq.size() >= capacity) {
                LinkedHashSet<Long> b = bucket(minFreq);
                Iterator<Long> it = b.iterator();
                long victim = it.next();
                it.remove();
                freq.remove(victim);
            }
            freq.put(key, 1);
            bucket(1).add(key);
            minFreq = 1;
            return false;
        }

        private LinkedHashSet<Long> bucket(int f) {
            return buckets.computeIfAbsent(f, x -> new LinkedHashSet<>());
        }

        public String name() {
            return "LFU";
        }
    }

    /**
     * 2Q (Johnson e Shasha, 1994): chaves novas entram numa fila FIFO de entrada (A1in, 25%); quem sai dela
     * vira "fantasma" (A1out, só a chave, 50% do tamanho). Só uma chave que volta enquanto é fantasma entra
     * na área principal LRU (Am). Um scan passa pela A1in e não toca a Am.
     */
    static final class TwoQ implements Cache {
        private final int capacity, kin, kout;
        private final LinkedHashSet<Long> a1in = new LinkedHashSet<>();
        private final LinkedHashSet<Long> a1out = new LinkedHashSet<>();
        private final LinkedHashMap<Long, Boolean> am;

        TwoQ(int capacity) {
            this.capacity = capacity;
            this.kin = Math.max(1, capacity / 4);
            this.kout = Math.max(1, capacity / 2);
            this.am = new LinkedHashMap<>(capacity * 2, 0.75f, true);
        }

        public boolean access(long key) {
            if (am.get(key) != null) return true;
            if (a1in.contains(key)) return true;
            if (a1out.remove(key)) {
                reclaim();
                am.put(key, Boolean.TRUE);
            } else {
                reclaim();
                a1in.add(key);
            }
            return false;
        }

        private void reclaim() {
            if (a1in.size() + am.size() < capacity) return;
            if (a1in.size() > kin || am.isEmpty()) {
                Iterator<Long> it = a1in.iterator();
                long k = it.next();
                it.remove();
                a1out.add(k);
                if (a1out.size() > kout) {
                    Iterator<Long> o = a1out.iterator();
                    o.next();
                    o.remove();
                }
            } else {
                Iterator<Long> it = am.keySet().iterator();
                it.next();
                it.remove();
            }
        }

        public String name() {
            return "2Q";
        }
    }

    /**
     * Ótimo de Bélády: conhecendo o futuro, expulsa a chave cujo próximo uso está mais longe. Impossível na
     * prática; serve de teto para saber quanto acerto ainda existe.
     */
    static double beladyHitRate(long[] trace, int capacity) {
        int n = trace.length;
        int[] next = new int[n];
        Map<Long, Integer> last = new HashMap<>();
        for (int i = n - 1; i >= 0; i--) {
            Integer j = last.get(trace[i]);
            next[i] = j == null ? Integer.MAX_VALUE : j;
            last.put(trace[i], i);
        }
        HashMap<Long, Integer> inCache = new HashMap<>();   // chave -> próximo uso
        PriorityQueue<long[]> heap = new PriorityQueue<>((a, b) -> Long.compare(b[0], a[0])); // [próximo uso, chave]
        long hits = 0;
        for (int i = 0; i < n; i++) {
            long k = trace[i];
            if (inCache.containsKey(k)) {
                hits++;
            } else if (inCache.size() >= capacity) {
                while (inCache.get(heap.peek()[1]) == null || inCache.get(heap.peek()[1]) != heap.peek()[0]) {
                    heap.poll();                                // entrada velha: a chave já tem outro próximo uso
                }
                if (next[i] >= heap.peek()[0]) continue;        // a nova chave volta mais tarde que todas: nem entra
                inCache.remove(heap.poll()[1]);
            }
            inCache.put(k, next[i]);
            heap.add(new long[]{next[i], k});
        }
        return (double) hits / n;
    }
}
