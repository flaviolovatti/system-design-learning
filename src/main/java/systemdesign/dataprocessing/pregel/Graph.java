package systemdesign.dataprocessing.pregel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Grafo dirigido em CSR (offsets + vizinhos ordenados), com peso inteiro por aresta.
 * Vizinhos de v: adj[off[v]] .. adj[off[v+1]-1].
 */
final class Graph {
    final int n;
    final int[] off;
    final int[] adj;
    final int[] wt;
    final String[] names;

    private Graph(int n, int[] off, int[] adj, int[] wt, String[] names) {
        this.n = n;
        this.off = off;
        this.adj = adj;
        this.wt = wt;
        this.names = names;
    }

    int m() {
        return adj.length;
    }

    int outDeg(int v) {
        return off[v + 1] - off[v];
    }

    String name(int v) {
        return names != null ? names[v] : Integer.toString(v);
    }

    /** Monta a partir de arestas (u, v, peso): tira laços e duplicatas, ordena vizinhos. */
    static Graph of(int n, List<int[]> edges, String[] names) {
        long[] keys = new long[edges.size()];
        int[] wOf = new int[edges.size()];
        int k = 0;
        for (int[] e : edges) {
            if (e[0] == e[1]) continue;
            keys[k] = ((long) e[0] << 32) | e[1];
            wOf[k] = e[2];
            k++;
        }
        Integer[] idx = new Integer[k];
        for (int i = 0; i < k; i++) idx[i] = i;
        final long[] kk = keys;
        Arrays.sort(idx, (a, b) -> Long.compare(kk[a], kk[b]));
        int[] off = new int[n + 1];
        int[] adj = new int[k];
        int[] wt = new int[k];
        int c = 0;
        long prev = -1;
        for (int i = 0; i < k; i++) {
            long key = keys[idx[i]];
            if (key == prev) continue;
            prev = key;
            int u = (int) (key >>> 32);
            adj[c] = (int) key;
            wt[c] = wOf[idx[i]];
            off[u + 1]++;
            c++;
        }
        for (int v = 0; v < n; v++) off[v + 1] += off[v];
        return new Graph(n, off, Arrays.copyOf(adj, c), Arrays.copyOf(wt, c), names);
    }

    /** Versão não dirigida (cada aresta nos dois sentidos), para componentes conexos. */
    Graph symmetric() {
        List<int[]> e = new ArrayList<>(2 * m());
        for (int u = 0; u < n; u++)
            for (int i = off[u]; i < off[u + 1]; i++) {
                e.add(new int[]{u, adj[i], wt[i]});
                e.add(new int[]{adj[i], u, wt[i]});
            }
        return of(n, e, names);
    }

    /** Grafo transposto (arestas de entrada), para o Gauss-Seidel que puxa dos vizinhos de entrada. */
    Graph transpose() {
        List<int[]> e = new ArrayList<>(m());
        for (int u = 0; u < n; u++)
            for (int i = off[u]; i < off[u + 1]; i++) e.add(new int[]{adj[i], u, wt[i]});
        return of(n, e, names);
    }

    int[] inDegree() {
        int[] d = new int[n];
        for (int x : adj) d[x]++;
        return d;
    }

    static int edgeWeight(int u, int v) {
        return 1 + Integer.remainderUnsigned(Rng.mix(u * 31 + v * 1_000_003), 9);
    }

    /** O grafo de 10 vértices do passo a passo (e do simulador da página). */
    static Graph small() {
        String[] nm = {"A", "B", "C", "D", "E", "F", "G", "H", "I", "J"};
        int[][] e = {
            {0, 1, 4}, {0, 2, 1}, {2, 1, 2}, {1, 3, 5}, {2, 3, 8}, {3, 4, 3}, {4, 5, 1},
            {5, 3, 2}, {3, 9, 2}, {4, 9, 6}, {6, 7, 1}, {7, 8, 2}, {8, 6, 1}
        };
        return of(10, new ArrayList<>(Arrays.asList(e)), nm);
    }

    /**
     * Grafo "tipo web": vértices agrupados em sites com ids contíguos; 10% sem links de saída;
     * grau de saída de cauda longa; 75% dos links dentro do site, o resto para o grafo inteiro,
     * 80% deles por ligação preferencial entre os links globais (cria hubs de entrada); 3 portais com 2.000 links de saída.
     */
    static Graph web(long seed, int n) {
        Rng r = new Rng(seed);
        int[] siteStart = new int[n];
        int[] siteEnd = new int[n];
        int v0 = 0;
        while (v0 < n) {
            double u = r.unit();
            int size = 8 + (int) (u * u * u * 300);
            int end = Math.min(n, v0 + size);
            for (int v = v0; v < end; v++) {
                siteStart[v] = v0;
                siteEnd[v] = end;
            }
            v0 = end;
        }
        int[] portals = {siteStart[n / 7], siteStart[n / 2], siteStart[(int) (n * 0.83)]};
        List<int[]> e = new ArrayList<>();
        int[] targets = new int[n * 40];
        int nt = 0;
        for (int v = 0; v < n; v++) {
            int deg;
            boolean portal = v == portals[0] || v == portals[1] || v == portals[2];
            if (portal) deg = 2000;
            else if (r.unit() < 0.10) deg = 0;
            else deg = Math.min(200, 1 + (int) (4 / Math.sqrt(Math.max(r.unit(), 1e-12))));
            for (int j = 0; j < deg; j++) {
                int t;
                double p = r.unit();
                boolean global = portal || p >= 0.75;
                if (!global) {
                    t = siteStart[v] + r.below(siteEnd[v] - siteStart[v]);
                } else if (nt > 0 && r.unit() < 0.8) {
                    t = targets[r.below(nt)];
                } else {
                    t = r.below(n);
                }
                if (t == v) continue;
                e.add(new int[]{v, t, edgeWeight(v, t)});
                if (global && !portal && nt < targets.length) targets[nt++] = t;
            }
        }
        return of(n, e, null);
    }

    /** Cópia do grafo com um supernó: o vértice hub ganha links de saída para os vértices 1..k. */
    Graph withSuperNode(int hub, int k) {
        List<int[]> e = new ArrayList<>(m() + k);
        for (int u = 0; u < n; u++)
            for (int i = off[u]; i < off[u + 1]; i++) e.add(new int[]{u, adj[i], wt[i]});
        for (int v = 1; v <= k; v++) if (v != hub) e.add(new int[]{hub, v, edgeWeight(hub, v)});
        return of(n, e, names);
    }

    /** Cópia com k arestas novas sorteadas (semente fixa), como um dia de links novos. */
    Graph withRandomEdges(long seed, int k) {
        Rng r = new Rng(seed);
        List<int[]> e = new ArrayList<>(m() + k);
        for (int u = 0; u < n; u++)
            for (int i = off[u]; i < off[u + 1]; i++) e.add(new int[]{u, adj[i], wt[i]});
        for (int j = 0; j < k; j++) {
            int u = r.below(n), v = r.below(n);
            e.add(new int[]{u, v, edgeWeight(u, v)});
        }
        return of(n, e, names);
    }

    /** Grade rows × cols não dirigida: diâmetro grande, como uma malha viária. */
    static Graph grid(int rows, int cols) {
        List<int[]> e = new ArrayList<>();
        for (int i = 0; i < rows; i++)
            for (int j = 0; j < cols; j++) {
                int v = i * cols + j;
                if (j + 1 < cols) {
                    e.add(new int[]{v, v + 1, 1});
                    e.add(new int[]{v + 1, v, 1});
                }
                if (i + 1 < rows) {
                    e.add(new int[]{v, v + cols, 1});
                    e.add(new int[]{v + cols, v, 1});
                }
            }
        return of(rows * cols, e, null);
    }
}
