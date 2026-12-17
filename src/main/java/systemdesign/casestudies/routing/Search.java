package systemdesign.casestudies.routing;

import java.util.Arrays;

/**
 * Buscas ponto a ponto sobre a malha, todas com o mesmo contador de trabalho:
 * "nós assentados" (saíram da fila com a distância final) e "arestas relaxadas".
 * A fila guarda (distância << 20 | nó): empate na distância sai pelo menor id, sempre igual.
 */
final class Search {

    record Result(long dist, int settled, int relaxed, int[] parentEdge) { }

    static final long INF = Long.MAX_VALUE / 4;

    /** Heap binário de longs com remoção preguiçosa (entradas velhas são ignoradas). */
    static final class LongHeap {
        long[] a = new long[64];
        int size;
        void push(long v) {
            if (size == a.length) a = Arrays.copyOf(a, size * 2);
            int i = size++;
            while (i > 0) { int p = (i - 1) >> 1; if (a[p] <= v) break; a[i] = a[p]; i = p; }
            a[i] = v;
        }
        long peek() { return a[0]; }
        long pop() {
            long top = a[0], v = a[--size];
            int i = 0;
            while (true) {
                int c = 2 * i + 1;
                if (c >= size) break;
                if (c + 1 < size && a[c + 1] < a[c]) c++;
                if (a[c] >= v) break;
                a[i] = a[c]; i = c;
            }
            if (size > 0) a[i] = v;
            return top;
        }
        boolean isEmpty() { return size == 0; }
        void clear() { size = 0; }
    }

    static long key(long d, int v) { return (d << 20) | v; }
    static int node(long k) { return (int) (k & 0xFFFFF); }
    static long prio(long k) { return k >>> 20; }

    /** Dijkstra de s; para em t (ou percorre tudo se t &lt; 0). */
    static Result dijkstra(RoadNetwork g, int[] wt, int s, int t) {
        long[] d = new long[g.n]; Arrays.fill(d, INF);
        int[] par = new int[g.n]; Arrays.fill(par, -1);
        boolean[] done = new boolean[g.n];
        LongHeap q = new LongHeap();
        d[s] = 0; q.push(key(0, s));
        int settled = 0, relaxed = 0;
        while (!q.isEmpty()) {
            long k = q.pop(); int u = node(k);
            if (done[u]) continue;
            done[u] = true; settled++;
            if (u == t) break;
            for (int i = g.adjStart[u]; i < g.adjStart[u + 1]; i++) {
                int v = g.adjNode[i], e = g.adjEdge[i];
                relaxed++;
                long nd = d[u] + wt[e];
                if (nd < d[v]) { d[v] = nd; par[v] = e; q.push(key(nd, v)); }
            }
        }
        return new Result(t < 0 ? 0 : d[t], settled, relaxed, par);
    }

    /** Distâncias de s para todos (usado por landmarks e pela matriz). */
    static long[] allDistances(RoadNetwork g, int[] wt, int s) {
        long[] d = new long[g.n]; Arrays.fill(d, INF);
        boolean[] done = new boolean[g.n];
        LongHeap q = new LongHeap();
        d[s] = 0; q.push(key(0, s));
        while (!q.isEmpty()) {
            int u = node(q.pop());
            if (done[u]) continue;
            done[u] = true;
            for (int i = g.adjStart[u]; i < g.adjStart[u + 1]; i++) {
                int v = g.adjNode[i];
                long nd = d[u] + wt[g.adjEdge[i]];
                if (nd < d[v]) { d[v] = nd; q.push(key(nd, v)); }
            }
        }
        return d;
    }

    /** Dijkstra bidirecional: alterna os lados e para quando topo(frente) + topo(trás) ≥ melhor. */
    static Result bidirectional(RoadNetwork g, int[] wt, int s, int t) {
        long[][] d = {new long[g.n], new long[g.n]};
        Arrays.fill(d[0], INF); Arrays.fill(d[1], INF);
        boolean[][] done = {new boolean[g.n], new boolean[g.n]};
        LongHeap[] q = {new LongHeap(), new LongHeap()};
        d[0][s] = 0; q[0].push(key(0, s));
        d[1][t] = 0; q[1].push(key(0, t));
        long best = s == t ? 0 : INF;
        int settled = 0, relaxed = 0, side = 0;
        while (!q[0].isEmpty() && !q[1].isEmpty()) {
            if (prio(q[0].peek()) + prio(q[1].peek()) >= best) break;
            int u = node(q[side].pop());
            if (!done[side][u]) {
                done[side][u] = true; settled++;
                for (int i = g.adjStart[u]; i < g.adjStart[u + 1]; i++) {
                    int v = g.adjNode[i];
                    relaxed++;
                    long nd = d[side][u] + wt[g.adjEdge[i]];
                    if (nd < d[side][v]) { d[side][v] = nd; q[side].push(key(nd, v)); }
                    if (d[1 - side][v] < INF) best = Math.min(best, nd + d[1 - side][v]);
                }
            }
            side = 1 - side;
        }
        return new Result(best, settled, relaxed, null);
    }

    /** Heurística do A*: estima o tempo restante a partir da distância em linha reta. */
    interface Heuristic { long h(int v, int t); }

    static Heuristic straightLine(RoadNetwork g, double speedKmh) {
        double ms = speedKmh / 3.6;
        return (v, t) -> (long) Math.floor(g.euclid(v, t) / ms * 1000);
    }

    /** ALT: desigualdade triangular com distâncias pré-calculadas a partir de landmarks. */
    static Heuristic landmarks(long[][] fromL) {
        return (v, t) -> {
            long best = 0;
            for (long[] d : fromL) best = Math.max(best, Math.abs(d[t] - d[v]));
            return best;
        };
    }

    static Result astar(RoadNetwork g, int[] wt, int s, int t, Heuristic hf) {
        long[] d = new long[g.n]; Arrays.fill(d, INF);
        int[] par = new int[g.n]; Arrays.fill(par, -1);
        boolean[] done = new boolean[g.n];
        LongHeap q = new LongHeap();
        d[s] = 0; q.push(key(hf.h(s, t), s));
        int settled = 0, relaxed = 0;
        while (!q.isEmpty()) {
            int u = node(q.pop());
            if (done[u]) continue;
            done[u] = true; settled++;
            if (u == t) break;
            for (int i = g.adjStart[u]; i < g.adjStart[u + 1]; i++) {
                int v = g.adjNode[i], e = g.adjEdge[i];
                if (done[v]) continue;      // com heurística inadmissível, um nó fechado não reabre
                relaxed++;
                long nd = d[u] + wt[e];
                if (nd < d[v]) { d[v] = nd; par[v] = e; q.push(key(nd + hf.h(v, t), v)); }
            }
        }
        return new Result(d[t], settled, relaxed, par);
    }

    /** Arestas do caminho s → t a partir do vetor de pais. */
    static int[] path(RoadNetwork g, int[] par, int s, int t) {
        int len = 0;
        for (int v = t; v != s; v = g.eu[par[v]] == v ? g.ev[par[v]] : g.eu[par[v]]) len++;
        int[] p = new int[len];
        int k = len;
        for (int v = t; v != s; v = g.eu[par[v]] == v ? g.ev[par[v]] : g.eu[par[v]]) p[--k] = par[v];
        return p;
    }

    static long cost(int[] path, int[] wt) {
        long c = 0;
        for (int e : path) c += wt[e];
        return c;
    }
}
