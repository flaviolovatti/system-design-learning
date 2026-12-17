package systemdesign.casestudies.routing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * CH customizável (CCH, Dibbelt, Strasser e Wagner): separa o que depende só do mapa do que
 * depende dos pesos.
 *
 * Fase 1 (topologia, offline, uma vez): ordem por grau mínimo e contração SEM busca de testemunha:
 * todo par de vizinhos vira aresta. Gera mais atalhos, mas eles valem para qualquer peso.
 * Fase 2 (customização, a cada mudança de trânsito): recalcula os pesos de baixo para cima,
 * percorrendo os triângulos (v, u, w) com v abaixo de u e w: c(u,w) = min(c(u,w), c(v,u)+c(v,w)).
 * Consulta: busca para cima dos dois lados, como na CH.
 */
final class CustomizableCH {

    final RoadNetwork g;
    final int[] rank;
    final int[] upStart, upNode, upEdge;     // aresta para cima: índice no vetor de pesos
    final int edges;
    final int[] origOf;                       // aresta da CCH → aresta original (−1 se só atalho)
    long[] w;
    long triangles;

    CustomizableCH(RoadNetwork g) {
        this.g = g;
        int n = g.n;
        List<TreeSet<Integer>> nb = new ArrayList<>();
        for (int v = 0; v < n; v++) {
            TreeSet<Integer> s = new TreeSet<>();
            for (int i = g.adjStart[v]; i < g.adjStart[v + 1]; i++) s.add(g.adjNode[i]);
            nb.add(s);
        }
        TreeSet<Long> q = new TreeSet<>();
        for (int v = 0; v < n; v++) q.add(((long) nb.get(v).size() << 20) | v);
        rank = new int[n];
        int[][] upper = new int[n][];
        boolean[] gone = new boolean[n];
        int r = 0;
        while (!q.isEmpty()) {
            int v = (int) (q.pollFirst() & 0xFFFFF);
            rank[v] = r++;
            gone[v] = true;
            TreeSet<Integer> s = nb.get(v);
            upper[v] = s.stream().mapToInt(Integer::intValue).toArray();
            for (int u : upper[v]) q.remove(((long) nb.get(u).size() << 20) | u);
            for (int u : upper[v]) {
                nb.get(u).remove(v);
                for (int x : upper[v]) if (x != u) nb.get(u).add(x);
            }
            for (int u : upper[v]) q.add(((long) nb.get(u).size() << 20) | u);
        }
        upStart = new int[n + 1];
        for (int v = 0; v < n; v++) upStart[v + 1] = upStart[v] + upper[v].length;
        edges = upStart[n];
        upNode = new int[edges]; upEdge = new int[edges];
        Map<Long, Integer> idx = new HashMap<>();       // só consulta, nunca iterado
        for (int v = 0; v < n; v++) {
            int[] us = upper[v].clone();
            Arrays.sort(us);
            for (int i = 0; i < us.length; i++) {
                int k = upStart[v] + i;
                upNode[k] = us[i]; upEdge[k] = k;
                idx.put(pair(v, us[i]), k);
            }
        }
        this.index = idx;
        origOf = new int[edges];
        Arrays.fill(origOf, -1);
        for (int e = 0; e < g.m; e++) origOf[idx.get(pair(g.eu[e], g.ev[e]))] = e;
    }

    private final Map<Long, Integer> index;

    private static long pair(int a, int b) { return a < b ? ((long) a << 32) | b : ((long) b << 32) | a; }

    int shortcuts() { return edges - g.m; }

    /** Customização: pesos originais e depois triângulos inferiores em ordem de rank. */
    void customize(int[] weight) {
        w = new long[edges];
        for (int k = 0; k < edges; k++) w[k] = origOf[k] >= 0 ? weight[origOf[k]] : Search.INF;
        Integer[] order = new Integer[g.n];
        for (int v = 0; v < g.n; v++) order[rank[v]] = v;
        triangles = 0;
        for (int r = 0; r < g.n; r++) {
            int v = order[r];
            for (int i = upStart[v]; i < upStart[v + 1]; i++)
                for (int j = i + 1; j < upStart[v + 1]; j++) {
                    triangles++;
                    long via = w[i] + w[j];
                    if (via >= Search.INF) continue;
                    int k = index.get(pair(upNode[i], upNode[j]));
                    if (via < w[k]) w[k] = via;
                }
        }
    }

    /** Consulta: busca para cima completa dos dois lados (correta para qualquer customização). */
    Search.Result query(int s, int t) {
        long[] ds = new long[g.n], dt = new long[g.n];
        Arrays.fill(ds, Search.INF); Arrays.fill(dt, Search.INF);
        int a = up(s, ds), b = up(t, dt);
        long best = Search.INF;
        for (int v = 0; v < g.n; v++) if (ds[v] < Search.INF && dt[v] < Search.INF) best = Math.min(best, ds[v] + dt[v]);
        return new Search.Result(best, a + b, 0, null);
    }

    private int up(int s, long[] d) {
        Search.LongHeap q = new Search.LongHeap();
        d[s] = 0; q.push(Search.key(0, s));
        int settled = 0;
        while (!q.isEmpty()) {
            long key = q.pop(); int u = Search.node(key); long du = Search.prio(key);
            if (du > d[u]) continue;
            settled++;
            for (int i = upStart[u]; i < upStart[u + 1]; i++) {
                if (w[i] >= Search.INF) continue;
                long nd = du + w[i];
                int v = upNode[i];
                if (nd < d[v]) { d[v] = nd; q.push(Search.key(nd, v)); }
            }
        }
        return settled;
    }
}
