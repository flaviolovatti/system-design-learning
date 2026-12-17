package systemdesign.dataprocessing.pregel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Motor BSP em memória no estilo Pregel. Em cada superpasso, todo vértice ativo (ou que recebeu
 * mensagem) roda compute(); as mensagens enviadas só são entregues no superpasso seguinte, depois
 * da barreira. Os vértices rodam em ordem de id, então a saída é determinística.
 *
 * A entrega sempre combina (soma ou mínimo): o resultado é o mesmo com ou sem combiner. O que muda
 * é a contagem: sem combiner, cada send() é uma mensagem; com combiner, cada worker manda no
 * máximo uma mensagem por vértice de destino por superpasso.
 */
final class Pregel {

    enum Combine { SUM, MIN }

    interface Program {
        Combine combine();

        double init(Pregel p, int v);

        void compute(Pregel p, int v, boolean hasMsg, double msg);

        /** Roda entre superpassos, com os agregadores do superpasso que acabou. true = parar. */
        default boolean master(Pregel p) {
            return false;
        }
    }

    /** Premissas do tempo modelado, em microssegundos. */
    static final double US_VERTEX = 1.0, US_MSG = 0.1, US_REMOTE = 1.0, BARRIER_MS = 2.0;

    /** Contadores de um superpasso. */
    record Step(int superstep, int computed, long raw, long rawRemote, long comb, long combRemote,
                double msNoComb, double msComb, int slowestNoComb, int slowestComb, double avgMsNoComb, double avgMsComb) {
    }

    final Graph g;
    final int[] part;
    final int workers;
    final Program prog;
    final double[] value;
    final boolean[] halted;
    final double[] agg = new double[4];
    private final double[] aggNext = new double[4];
    private double[] inbox, next;
    private boolean[] hasIn, hasNext;
    private final int[] mask;
    private final long[] wVert, wSend, wRecvRaw, wRecvComb, wRemoteRaw, wRemoteComb;
    int superstep;
    private int cur;
    final List<Step> steps = new ArrayList<>();

    Pregel(Graph g, int[] part, int workers, Program prog) {
        this.g = g;
        this.part = part;
        this.workers = workers;
        this.prog = prog;
        int n = g.n;
        value = new double[n];
        halted = new boolean[n];
        inbox = new double[n];
        next = new double[n];
        hasIn = new boolean[n];
        hasNext = new boolean[n];
        mask = new int[n];
        wVert = new long[workers];
        wSend = new long[workers];
        wRecvRaw = new long[workers];
        wRecvComb = new long[workers];
        wRemoteRaw = new long[workers];
        wRemoteComb = new long[workers];
    }

    static int[] hashPartition(int n, int w) {
        int[] p = new int[n];
        for (int v = 0; v < n; v++) p[v] = Integer.remainderUnsigned(Rng.mix(v), w);
        return p;
    }

    static int[] rangePartition(int n, int w) {
        int[] p = new int[n];
        for (int v = 0; v < n; v++) p[v] = (int) ((long) v * w / n);
        return p;
    }

    /** Intervalos de ids com o mesmo número de arestas de saída em cada worker. */
    static int[] edgeBalancedRange(Graph g, int w) {
        int[] p = new int[g.n];
        long m = g.m();
        for (int v = 0; v < g.n; v++) p[v] = (int) Math.min(w - 1, (long) g.off[v] * w / Math.max(1, m));
        return p;
    }

    private long rawSends;
    private long rawRemote;

    void send(int u, double val) {
        int wFrom = part[cur];
        int wTo = part[u];
        rawSends++;
        wSend[wFrom]++;
        wRecvRaw[wTo]++;
        if (wTo != wFrom) {
            rawRemote++;
            wRemoteRaw[wFrom]++;
        }
        int bit = 1 << wFrom;
        if ((mask[u] & bit) == 0) {
            mask[u] |= bit;
            wRecvComb[wTo]++;
            if (wTo != wFrom) wRemoteComb[wFrom]++;
        }
        if (!hasNext[u]) {
            hasNext[u] = true;
            next[u] = val;
        } else if (prog.combine() == Combine.SUM) {
            next[u] += val;
        } else if (val < next[u]) {
            next[u] = val;
        }
    }

    void voteToHalt(int v) {
        halted[v] = true;
    }

    void aggregate(int slot, double x) {
        aggNext[slot] += x;
    }

    /** Roda até não haver vértice ativo nem mensagem, até o master pedir, ou até maxSteps. */
    Pregel run(int maxSteps) {
        for (int v = 0; v < g.n; v++) value[v] = prog.init(this, v);
        superstep = 0;
        while (superstep < maxSteps) {
            Arrays.fill(aggNext, 0);
            Arrays.fill(wVert, 0);
            Arrays.fill(wSend, 0);
            Arrays.fill(wRecvRaw, 0);
            Arrays.fill(wRecvComb, 0);
            Arrays.fill(wRemoteRaw, 0);
            Arrays.fill(wRemoteComb, 0);
            rawSends = 0;
            rawRemote = 0;
            int computed = 0;
            for (int v = 0; v < g.n; v++) {
                if (halted[v] && !hasIn[v]) continue;
                halted[v] = false;
                cur = v;
                computed++;
                wVert[part[v]]++;
                prog.compute(this, v, hasIn[v], hasIn[v] ? inbox[v] : 0);
            }
            long comb = 0, combRemote = 0;
            for (int u = 0; u < g.n; u++) {
                if (mask[u] == 0) continue;
                comb += Integer.bitCount(mask[u]);
                combRemote += Integer.bitCount(mask[u] & ~(1 << part[u]));
                mask[u] = 0;
            }
            double maxA = 0, maxB = 0, sumA = 0, sumB = 0;
            int slowA = 0, slowB = 0;
            for (int w = 0; w < workers; w++) {
                double a = wVert[w] * US_VERTEX + (wSend[w] + wRecvRaw[w]) * US_MSG + wRemoteRaw[w] * US_REMOTE;
                double b = wVert[w] * US_VERTEX + (wSend[w] + wRecvComb[w]) * US_MSG + wRemoteComb[w] * US_REMOTE;
                sumA += a;
                sumB += b;
                if (a > maxA) { maxA = a; slowA = w; }
                if (b > maxB) { maxB = b; slowB = w; }
            }
            steps.add(new Step(superstep, computed, rawSends, rawRemote, comb, combRemote,
                maxA / 1000 + BARRIER_MS, maxB / 1000 + BARRIER_MS, slowA, slowB,
                sumA / workers / 1000 + BARRIER_MS, sumB / workers / 1000 + BARRIER_MS));
            double[] t = inbox;
            inbox = next;
            next = t;
            boolean[] tb = hasIn;
            hasIn = hasNext;
            hasNext = tb;
            Arrays.fill(hasNext, false);
            System.arraycopy(aggNext, 0, agg, 0, agg.length);
            boolean pending = false;
            for (int v = 0; v < g.n && !pending; v++) pending = hasIn[v] || !halted[v];
            superstep++;
            if (prog.master(this)) break;
            if (!pending) break;
        }
        return this;
    }

    long totalRaw() {
        return steps.stream().mapToLong(Step::raw).sum();
    }

    long totalComb() {
        return steps.stream().mapToLong(Step::comb).sum();
    }

    long totalCombRemote() {
        return steps.stream().mapToLong(Step::combRemote).sum();
    }

    long totalRawRemote() {
        return steps.stream().mapToLong(Step::rawRemote).sum();
    }
}
