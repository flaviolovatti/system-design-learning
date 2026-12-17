package systemdesign.casestudies.routing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Contraction hierarchies (Geisberger et al., 2008), versão didática para grafo não direcionado.
 *
 * Pré-processamento: os nós são "contraídos" um a um, do menos para o mais importante.
 * Contrair v = tirá-lo do grafo e, para cada par de vizinhos (u, w), adicionar um atalho u–w
 * com peso c(u,v)+c(v,w) se não houver caminho tão curto sem passar por v (busca de testemunha).
 * A ordem vem da heurística "diferença de arestas" (atalhos criados − arestas removidas) mais
 * o número de vizinhos já contraídos, com atualização preguiçosa; ou é aleatória, para comparar.
 *
 * Consulta: Dijkstra bidirecional que só sobe na ordem (de nó menos para mais importante).
 */
final class ContractionHierarchy {

    final RoadNetwork g;
    final int[] rank;
    // grafo de busca: para cada nó, as arestas para nós de rank maior
    final int[] upStart, upNode;
    final long[] upW;
    int shortcuts, witnessSearches;
    long witnessSettled;

    private final List<int[]> nbr = new ArrayList<>(), wgt = new ArrayList<>();
    private final int[] deg;
    private final boolean[] contracted;
    private final int[] deleted;
    private static final int SETTLE_LIMIT = 1000;

    ContractionHierarchy(RoadNetwork g, int[] weight, boolean randomOrder, long seed) {
        this.g = g;
        int n = g.n;
        deg = new int[n]; contracted = new boolean[n]; deleted = new int[n];
        for (int v = 0; v < n; v++) {
            int d = g.adjStart[v + 1] - g.adjStart[v];
            int[] a = new int[Math.max(4, d)], b = new int[Math.max(4, d)];
            for (int i = 0; i < d; i++) { a[i] = g.adjNode[g.adjStart[v] + i]; b[i] = weight[g.adjEdge[g.adjStart[v] + i]]; }
            nbr.add(a); wgt.add(b); deg[v] = d;
        }
        wd = new long[n]; Arrays.fill(wd, Search.INF);
        rank = new int[n];
        List<long[]> up = new ArrayList<>();     // {de, para, peso}
        int next = 0;
        if (randomOrder) {
            int[] order = new int[n];
            for (int i = 0; i < n; i++) order[i] = i;
            Random r = new Random(seed);
            for (int i = n - 1; i > 0; i--) { int j = r.nextInt(i + 1); int t = order[i]; order[i] = order[j]; order[j] = t; }
            for (int v : order) { rank[v] = next++; contract(v, up); }
        } else {
            Search.LongHeap q = new Search.LongHeap();
            for (int v = 0; v < n; v++) q.push(Search.key(priority(v), v));
            while (!q.isEmpty()) {
                int v = Search.node(q.pop());
                if (contracted[v]) continue;
                long p = priority(v);
                if (!q.isEmpty() && p > Search.prio(q.peek())) { q.push(Search.key(p, v)); continue; }
                rank[v] = next++;
                int[] nb = Arrays.copyOf(nbr.get(v), deg[v]);
                contract(v, up);
                for (int u : nb) if (!contracted[u]) { deleted[u]++; q.push(Search.key(priority(u), u)); }
            }
        }
        upStart = new int[n + 1];
        for (long[] e : up) upStart[(int) e[0] + 1]++;
        for (int v = 0; v < n; v++) upStart[v + 1] += upStart[v];
        upNode = new int[up.size()]; upW = new long[up.size()];
        int[] pos = Arrays.copyOf(upStart, n);
        for (long[] e : up) { int i = pos[(int) e[0]]++; upNode[i] = (int) e[1]; upW[i] = e[2]; }
    }

    int edges() { return upNode.length; }

    /** Prioridade ≥ 0: atalhos − arestas + vizinhos já contraídos (deslocada para caber na chave). */
    private long priority(int v) {
        int sc = simulate(v, false);
        return sc - activeDegree(v) + deleted[v] + 1000;
    }

    private int activeDegree(int v) {
        int c = 0;
        for (int i = 0; i < deg[v]; i++) if (!contracted[nbr.get(v)[i]]) c++;
        return c;
    }

    private void contract(int v, List<long[]> up) {
        for (int i = 0; i < deg[v]; i++) {
            int u = nbr.get(v)[i];
            if (!contracted[u]) up.add(new long[]{v, u, wgt.get(v)[i]});
        }
        simulate(v, true);
        contracted[v] = true;
    }

    /** Conta (ou adiciona, se apply) os atalhos necessários ao contrair v. */
    private int simulate(int v, boolean apply) {
        int[] nb = nbr.get(v), wv = wgt.get(v);
        int k = 0;
        int[] us = new int[deg[v]], cs = new int[deg[v]];
        for (int i = 0; i < deg[v]; i++) if (!contracted[nb[i]]) { us[k] = nb[i]; cs[k] = wv[i]; k++; }
        int count = 0;
        int maxC = 0;
        for (int i = 0; i < k; i++) maxC = Math.max(maxC, cs[i]);
        for (int i = 0; i < k; i++) {
            long limit = cs[i] + maxC;
            witness(us[i], v, limit);
            for (int j = i + 1; j < k; j++) {
                long via = (long) cs[i] + cs[j];
                if (wd[us[j]] > via) {
                    count++;
                    if (apply) addEdge(us[i], us[j], (int) via);
                }
            }
            resetWitness();
        }
        return count;
    }

    private void addEdge(int a, int b, int w) {
        if (!update(a, b, w)) {
            push(a, b, w); push(b, a, w);
            shortcuts++;
        } else update(b, a, w);
    }

    private boolean update(int a, int b, int w) {
        int[] nb = nbr.get(a), wa = wgt.get(a);
        for (int i = 0; i < deg[a]; i++) if (nb[i] == b) { if (w < wa[i]) wa[i] = w; return true; }
        return false;
    }

    private void push(int a, int b, int w) {
        if (deg[a] == nbr.get(a).length) {
            nbr.set(a, Arrays.copyOf(nbr.get(a), deg[a] * 2));
            wgt.set(a, Arrays.copyOf(wgt.get(a), deg[a] * 2));
        }
        nbr.get(a)[deg[a]] = b; wgt.get(a)[deg[a]] = w; deg[a]++;
    }

    // busca de testemunha: Dijkstra limitado de u sem passar por v nem por nós já contraídos
    private final long[] wd;
    private final int[] touched = new int[1 << 16];
    private int nTouched;

    private void witness(int u, int skip, long limit) {
        witnessSearches++;
        Search.LongHeap q = heap; q.clear();
        wd[u] = 0; touched[nTouched++] = u; q.push(Search.key(0, u));
        int settled = 0;
        while (!q.isEmpty() && settled < SETTLE_LIMIT) {
            long key = q.pop(); int x = Search.node(key); long dx = Search.prio(key);
            if (dx > wd[x]) continue;
            if (dx > limit) break;
            settled++;
            int[] nb = nbr.get(x), wx = wgt.get(x);
            for (int i = 0; i < deg[x]; i++) {
                int y = nb[i];
                if (y == skip || contracted[y]) continue;
                long nd = dx + wx[i];
                if (nd < wd[y]) {
                    if (wd[y] == Search.INF && nTouched < touched.length) touched[nTouched++] = y;
                    wd[y] = nd; q.push(Search.key(nd, y));
                }
            }
        }
        witnessSettled += settled;
    }

    private final Search.LongHeap heap = new Search.LongHeap();

    private void resetWitness() {
        for (int i = 0; i < nTouched; i++) wd[touched[i]] = Search.INF;
        nTouched = 0;
    }

    /** Consulta: sobe dos dois lados; cada lado para quando o topo da fila passa do melhor. */
    Search.Result query(int s, int t) {
        long[][] d = {dist0, dist1};
        LongHeapPair hp = new LongHeapPair();
        d[0][s] = 0; d[1][t] = 0;
        hp.q[0].push(Search.key(0, s)); hp.q[1].push(Search.key(0, t));
        List<Integer> seen = new ArrayList<>();
        seen.add(s); seen.add(t);
        long best = s == t ? 0 : Search.INF;
        int settled = 0, relaxed = 0, side = 0;
        boolean[] stop = new boolean[2];
        while (!(stop[0] && stop[1])) {
            if (stop[side] || hp.q[side].isEmpty()) { stop[side] = true; side = 1 - side; continue; }
            long key = hp.q[side].pop(); int u = Search.node(key); long du = Search.prio(key);
            if (du > d[side][u]) { side = 1 - side; continue; }
            if (du >= best) { stop[side] = true; side = 1 - side; continue; }
            settled++;
            if (d[1 - side][u] < Search.INF) best = Math.min(best, du + d[1 - side][u]);
            for (int i = upStart[u]; i < upStart[u + 1]; i++) {
                int v = upNode[i];
                relaxed++;
                long nd = du + upW[i];
                if (nd < d[side][v]) {
                    if (d[0][v] == Search.INF && d[1][v] == Search.INF) seen.add(v);
                    d[side][v] = nd; hp.q[side].push(Search.key(nd, v));
                }
            }
            side = 1 - side;
        }
        for (int v : seen) { dist0[v] = Search.INF; dist1[v] = Search.INF; }
        return new Search.Result(best, settled, relaxed, null);
    }

    private long[] dist0, dist1;

    void initQueryBuffers() {
        dist0 = new long[g.n]; dist1 = new long[g.n];
        Arrays.fill(dist0, Search.INF); Arrays.fill(dist1, Search.INF);
    }

    private static final class LongHeapPair {
        final Search.LongHeap[] q = {new Search.LongHeap(), new Search.LongHeap()};
    }

    /** Busca para cima completa a partir de s (sem parar): usada pela matriz com baldes. */
    int upwardAll(int s, long[] out, int[] visited) {
        Search.LongHeap q = new Search.LongHeap();
        out[s] = 0; q.push(Search.key(0, s));
        int cnt = 0;
        while (!q.isEmpty()) {
            long key = q.pop(); int u = Search.node(key); long du = Search.prio(key);
            if (du > out[u]) continue;
            visited[cnt++] = u;
            for (int i = upStart[u]; i < upStart[u + 1]; i++) {
                int v = upNode[i];
                long nd = du + upW[i];
                if (nd < out[v]) { out[v] = nd; q.push(Search.key(nd, v)); }
            }
        }
        return cnt;
    }
}
