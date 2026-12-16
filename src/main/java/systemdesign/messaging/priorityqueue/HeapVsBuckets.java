package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * Duas estruturas para uma fila com poucos níveis de prioridade: heap binário (java.util.PriorityQueue) e um
 * vetor de filas FIFO, uma por nível. Conta comparações (heap) e filas inspecionadas (buckets) num regime
 * estável: enche com {@code fill} mensagens e faz {@code ops} pares de inserir + retirar. Conta também
 * quantas retiradas saíram fora da ordem de chegada dentro do mesmo nível.
 */
public final class HeapVsBuckets {

    public record Report(String name, long work, long ops, long outOfOrder) {
        public double perOp() {
            return work / (double) ops;
        }
    }

    record Item(int prio, long seq) {
    }

    public static Report heap(boolean withSeq, int levels, int fill, int ops, int seed) {
        long[] cmp = {0};
        Comparator<Item> c = withSeq
                ? (a, b) -> {
                    cmp[0]++;
                    return a.prio != b.prio ? Integer.compare(a.prio, b.prio) : Long.compare(a.seq, b.seq);
                }
                : (a, b) -> {
                    cmp[0]++;
                    return Integer.compare(a.prio, b.prio);
                };
        PriorityQueue<Item> pq = new PriorityQueue<>(c);
        Rng rng = new Rng(seed);
        long seq = 0;
        for (int i = 0; i < fill; i++) {
            pq.add(new Item((int) (rng.next() % levels), seq++));
        }
        cmp[0] = 0;
        long[] last = new long[levels];
        java.util.Arrays.fill(last, -1);
        long bad = 0;
        for (int i = 0; i < ops; i++) {
            pq.add(new Item((int) (rng.next() % levels), seq++));
            Item x = pq.poll();
            if (x.seq < last[x.prio]) {
                bad++;
            }
            last[x.prio] = Math.max(last[x.prio], x.seq);
        }
        return new Report(withSeq ? "heap (prioridade, seq)" : "heap só por prioridade", cmp[0], 2L * ops, bad);
    }

    @SuppressWarnings("unchecked")
    public static Report buckets(int levels, int fill, int ops, int seed) {
        ArrayDeque<Item>[] b = new ArrayDeque[levels];
        for (int i = 0; i < levels; i++) {
            b[i] = new ArrayDeque<>();
        }
        Rng rng = new Rng(seed);
        long seq = 0;
        for (int i = 0; i < fill; i++) {
            int p = (int) (rng.next() % levels);
            b[p].add(new Item(p, seq++));
        }
        long work = 0;
        long[] last = new long[levels];
        java.util.Arrays.fill(last, -1);
        long bad = 0;
        for (int i = 0; i < ops; i++) {
            int p = (int) (rng.next() % levels);
            b[p].add(new Item(p, seq++));
            work++;                                   // inserir: 1 acesso
            int k = 0;
            while (true) {
                work++;                               // inspeciona a fila k
                if (!b[k].isEmpty()) {
                    break;
                }
                k++;
            }
            Item x = b[k].poll();
            if (x.seq < last[x.prio]) {
                bad++;
            }
            last[x.prio] = Math.max(last[x.prio], x.seq);
        }
        return new Report("buckets (" + levels + " filas FIFO)", work, 2L * ops, bad);
    }
}
