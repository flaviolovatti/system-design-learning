package systemdesign.casestudies.routing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Malha viária sintética: grade W × H de cruzamentos a ~100 m, com ruas locais (30 km/h),
 * avenidas a cada 10 quadras (50 km/h) e duas vias expressas em cada eixo (100 km/h).
 * Parte das ruas locais é removida (semente fixa) para a grade não ser regular demais.
 * Pesos em milissegundos, arredondados para cima: assim distância/velocidade máxima
 * nunca passa do tempo real e a heurística do A* continua admissível.
 * Grafo não direcionado em CSR; o peso fica num vetor separado para poder trocar o "trânsito".
 */
final class RoadNetwork {

    static final int LOCAL = 0, AVENUE = 1, HIGHWAY = 2;
    static final double[] SPEED_KMH = {30, 50, 100};
    static final String[] CLASS_NAME = {"local", "avenida", "expressa"};
    static final double MAX_SPEED_MS = 100 / 3.6;

    final int w, h, n;
    final double[] x, y;            // metros
    final int[] eu, ev, cls;        // arestas
    final double[] len;             // metros
    final int[] free;               // peso em ms com via livre
    final int[] adjStart, adjNode, adjEdge;
    final int m;

    static int classOf(int ax, int ay, int bx, int by) {
        boolean horizontal = ay == by;
        int line = horizontal ? ay : ax;
        if (line == 30 || line == 70) return HIGHWAY;
        if (line % 10 == 0) return AVENUE;
        return LOCAL;
    }

    RoadNetwork(int w, int h, long seed, double removeLocal) {
        this.w = w; this.h = h; this.n = w * h;
        Random r = new Random(seed);
        x = new double[n]; y = new double[n];
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++) {
                int v = j * w + i;
                // avenidas e expressas ficam retas; ruas locais têm um pequeno desvio
                boolean onMain = i % 10 == 0 || j % 10 == 0;
                x[v] = i * 100 + (onMain ? 0 : (r.nextDouble() - 0.5) * 30);
                y[v] = j * 100 + (onMain ? 0 : (r.nextDouble() - 0.5) * 30);
            }
        List<int[]> cand = new ArrayList<>();
        for (int j = 0; j < h; j++)
            for (int i = 0; i < w; i++) {
                if (i + 1 < w) cand.add(new int[]{j * w + i, j * w + i + 1, classOf(i, j, i + 1, j)});
                if (j + 1 < h) cand.add(new int[]{j * w + i, (j + 1) * w + i, classOf(i, j, i, j + 1)});
            }
        boolean[] keep = new boolean[cand.size()];
        for (int k = 0; k < cand.size(); k++) keep[k] = cand.get(k)[2] != LOCAL || r.nextDouble() >= removeLocal;
        // reconecta cruzamentos isolados devolvendo as ruas removidas na ordem, até tudo ficar conectado
        while (true) {
            boolean[] seen = reach(cand, keep);
            int fix = -1;
            for (int k = 0; k < cand.size() && fix < 0; k++)
                if (!keep[k] && seen[cand.get(k)[0]] != seen[cand.get(k)[1]]) fix = k;
            if (fix < 0) break;
            keep[fix] = true;
        }
        int cnt = 0;
        for (boolean b : keep) if (b) cnt++;
        m = cnt;
        eu = new int[m]; ev = new int[m]; cls = new int[m]; len = new double[m]; free = new int[m];
        int e = 0;
        for (int k = 0; k < cand.size(); k++) {
            if (!keep[k]) continue;
            int[] c = cand.get(k);
            eu[e] = c[0]; ev[e] = c[1]; cls[e] = c[2];
            len[e] = Math.hypot(x[c[0]] - x[c[1]], y[c[0]] - y[c[1]]);
            free[e] = (int) Math.ceil(len[e] / (SPEED_KMH[c[2]] / 3.6) * 1000);
            e++;
        }
        int[] deg = new int[n];
        for (int k = 0; k < m; k++) { deg[eu[k]]++; deg[ev[k]]++; }
        adjStart = new int[n + 1];
        for (int v = 0; v < n; v++) adjStart[v + 1] = adjStart[v] + deg[v];
        adjNode = new int[2 * m]; adjEdge = new int[2 * m];
        int[] pos = adjStart.clone();
        for (int k = 0; k < m; k++) {
            adjNode[pos[eu[k]]] = ev[k]; adjEdge[pos[eu[k]]++] = k;
            adjNode[pos[ev[k]]] = eu[k]; adjEdge[pos[ev[k]]++] = k;
        }
    }

    private boolean[] reach(List<int[]> cand, boolean[] keep) {
        List<List<Integer>> adj = new ArrayList<>();
        for (int v = 0; v < n; v++) adj.add(new ArrayList<>());
        for (int k = 0; k < cand.size(); k++)
            if (keep[k]) { adj.get(cand.get(k)[0]).add(cand.get(k)[1]); adj.get(cand.get(k)[1]).add(cand.get(k)[0]); }
        boolean[] seen = new boolean[n];
        ArrayDeque<Integer> q = new ArrayDeque<>();
        q.add(0); seen[0] = true;
        while (!q.isEmpty()) for (int u : adj.get(q.poll())) if (!seen[u]) { seen[u] = true; q.add(u); }
        return seen;
    }

    int node(int i, int j) { return j * w + i; }
    int col(int v) { return v % w; }
    int row(int v) { return v / w; }

    double euclid(int a, int b) { return Math.hypot(x[a] - x[b], y[a] - y[b]); }

    /** Pares origem-destino sorteados com semente fixa (distintos). */
    int[][] pairs(int count, long seed) {
        Random r = new Random(seed);
        int[][] p = new int[count][];
        for (int k = 0; k < count; k++) {
            int s = r.nextInt(n), t;
            do t = r.nextInt(n); while (t == s);
            p[k] = new int[]{s, t};
        }
        return p;
    }
}
