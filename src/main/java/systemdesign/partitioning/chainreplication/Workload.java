package systemdesign.partitioning.chainreplication;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Carga de leituras e escritas numa cadeia sem falhas, com tempos de propagação fixos.
 *
 * <p>Uma escrita que entra no head em t chega ao nó i (0 = head) em t + i·h e o ack volta a ele em
 * t + (2N − 2 − i)·h. Entre esses dois instantes o objeto está sujo no nó i. Isso basta para medir
 * quantas leituras do CRAQ precisam consultar o tail e o que cada jeito de ler devolve.
 */
final class Workload {

    enum Read { TAIL, CRAQ, LATEST, CLEAN }

    final int n;
    final double h; // ms por salto
    final double[] opTime;
    final boolean[] opWrite;
    final int[] opKey, opNode;
    private final double[][] writesOfKey; // tempos de entrada no head, por chave, em ordem

    /**
     * @param lambda operações por segundo
     * @param keys   chaves uniformes (1 = uma chave quente com toda a carga)
     */
    Workload(int n, double hMs, double lambda, double writeFrac, int keys, int ops, long seed) {
        this.n = n;
        this.h = hMs;
        Rng r = new Rng(seed);
        opTime = new double[ops];
        opWrite = new boolean[ops];
        opKey = new int[ops];
        opNode = new int[ops];
        List<List<Double>> wk = new ArrayList<>();
        for (int k = 0; k < keys; k++) wk.add(new ArrayList<>());
        double t = 0, meanGapMs = 1000.0 / lambda;
        for (int i = 0; i < ops; i++) {
            t += r.exp(meanGapMs);
            opTime[i] = t;
            opWrite[i] = r.nextDouble() < writeFrac;
            opKey[i] = keys == 1 ? 0 : r.nextInt(keys);
            opNode[i] = r.nextInt(n);
            if (opWrite[i]) wk.get(opKey[i]).add(t);
        }
        writesOfKey = new double[keys][];
        for (int k = 0; k < keys; k++) writesOfKey[k] = wk.get(k).stream().mapToDouble(Double::doubleValue).toArray();
    }

    /** Quantas escritas da chave já tinham chegado ao ponto (entrada + atraso) até o instante t. */
    private int countUpTo(int key, double t, double delay) {
        double[] w = writesOfKey[key];
        int lo = 0, hi = w.length;
        while (lo < hi) {
            int m = (lo + hi) >>> 1;
            if (w[m] + delay <= t) lo = m + 1;
            else hi = m;
        }
        return lo; // = versão
    }

    int applied(int node, int key, double t) {
        return countUpTo(key, t, node * h);
    }

    int acked(int node, int key, double t) {
        return countUpTo(key, t, (2 * n - 2 - node) * h);
    }

    int committed(int key, double t) {
        return applied(n - 1, key, t);
    }

    boolean dirty(int node, int key, double t) {
        return applied(node, key, t) > acked(node, key, t);
    }

    /** Fração das leituras em nós que não são o tail que encontram o objeto sujo. */
    double dirtyFraction() {
        long reads = 0, dirty = 0;
        for (int i = 0; i < opTime.length; i++) {
            if (opWrite[i] || opNode[i] == n - 1) continue;
            reads++;
            if (dirty(opNode[i], opKey[i], opTime[i])) dirty++;
        }
        return reads == 0 ? 0 : (double) dirty / reads;
    }

    record ReadStats(long reads, long uncommitted, long stale, long backInTime, long tailQueries, long readsAtTail) {
    }

    /** Avalia todas as leituras no modo dado. */
    ReadStats reads(Read mode) {
        long reads = 0, uncommitted = 0, stale = 0, back = 0, queries = 0, atTail = 0;
        int keys = writesOfKey.length;
        int[] maxDone = new int[keys];
        // leituras que ainda não terminaram: (fim, chave, versão)
        PriorityQueue<double[]> open = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        for (int i = 0; i < opTime.length; i++) {
            if (opWrite[i]) continue;
            double t = opTime[i];
            int key = opKey[i], node = mode == Read.TAIL ? n - 1 : opNode[i];
            while (!open.isEmpty() && open.peek()[0] < t) {
                double[] o = open.poll();
                maxDone[(int) o[1]] = Math.max(maxDone[(int) o[1]], (int) o[2]);
            }
            int v;
            double end = t;
            switch (mode) {
                case TAIL -> v = committed(key, t);
                case LATEST -> v = applied(node, key, t);
                case CLEAN -> v = acked(node, key, t);
                default -> {
                    if (node == n - 1 || !dirty(node, key, t)) v = applied(node, key, t);
                    else {
                        queries++;
                        v = committed(key, t + h);
                        end = t + 2 * h;
                    }
                }
            }
            if (node == n - 1) atTail++;
            reads++;
            if (v > committed(key, end)) uncommitted++;
            if (v < committed(key, t)) stale++;
            if (v < maxDone[key]) back++;
            open.add(new double[] {end, key, v});
        }
        return new ReadStats(reads, uncommitted, stale, back, queries, atTail);
    }
}
