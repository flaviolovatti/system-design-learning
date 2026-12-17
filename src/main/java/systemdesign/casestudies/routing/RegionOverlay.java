package systemdesign.casestudies.routing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Mapa particionado em regiões quadradas (ideia do CRP / multi-level Dijkstra).
 * Nó de fronteira = tem rua para outra região. Para cada região guardamos a "clique" de
 * distâncias entre as suas fronteiras, calculadas só por dentro dela.
 * Consulta s → t: ruas de verdade nas regiões de s e de t; no resto, só cliques e ruas de corte.
 * Mudou o trânsito numa região: recalcula a clique só dela.
 */
final class RegionOverlay {

    final RoadNetwork g;
    final int size, regions;
    final int[] region;
    final boolean[] boundary;
    final List<List<long[]>> clique = new ArrayList<>();   // por nó de fronteira: {destino, peso}
    int cliqueEdges, cutEdges, boundaryNodes;
    long buildSettled;

    RegionOverlay(RoadNetwork g, int size, int[] weight) {
        this.g = g; this.size = size;
        int rw = (g.w + size - 1) / size, rh = (g.h + size - 1) / size;
        regions = rw * rh;
        region = new int[g.n];
        for (int v = 0; v < g.n; v++) region[v] = (g.row(v) / size) * rw + g.col(v) / size;
        boundary = new boolean[g.n];
        for (int e = 0; e < g.m; e++)
            if (region[g.eu[e]] != region[g.ev[e]]) { boundary[g.eu[e]] = true; boundary[g.ev[e]] = true; cutEdges++; }
        for (int v = 0; v < g.n; v++) { clique.add(new ArrayList<>()); if (boundary[v]) boundaryNodes++; }
        for (int r = 0; r < regions; r++) rebuild(r, weight);
    }

    /** Recalcula a clique da região r; devolve quantos nós as buscas assentaram. */
    long rebuild(int r, int[] weight) {
        long settledHere = 0;
        for (int b = 0; b < g.n; b++) {
            if (region[b] != r || !boundary[b]) continue;
            cliqueEdges -= clique.get(b).size();
            clique.get(b).clear();
            long[] d = new long[g.n]; Arrays.fill(d, Search.INF);
            boolean[] done = new boolean[g.n];
            Search.LongHeap q = new Search.LongHeap();
            d[b] = 0; q.push(Search.key(0, b));
            while (!q.isEmpty()) {
                int u = Search.node(q.pop());
                if (done[u]) continue;
                done[u] = true; settledHere++;
                if (u != b && boundary[u]) clique.get(b).add(new long[]{u, d[u]});
                for (int i = g.adjStart[u]; i < g.adjStart[u + 1]; i++) {
                    int v = g.adjNode[i];
                    if (region[v] != r) continue;
                    long nd = d[u] + weight[g.adjEdge[i]];
                    if (nd < d[v]) { d[v] = nd; q.push(Search.key(nd, v)); }
                }
            }
            cliqueEdges += clique.get(b).size();
        }
        buildSettled += settledHere;
        return settledHere;
    }

    Search.Result query(int s, int t, int[] weight) {
        int rs = region[s], rt = region[t];
        long[] d = new long[g.n]; Arrays.fill(d, Search.INF);
        boolean[] done = new boolean[g.n];
        Search.LongHeap q = new Search.LongHeap();
        d[s] = 0; q.push(Search.key(0, s));
        int settled = 0, relaxed = 0;
        while (!q.isEmpty()) {
            int u = Search.node(q.pop());
            if (done[u]) continue;
            done[u] = true; settled++;
            if (u == t) break;
            boolean local = region[u] == rs || region[u] == rt;
            for (int i = g.adjStart[u]; i < g.adjStart[u + 1]; i++) {
                int v = g.adjNode[i];
                // fora das regiões de s e t, só a rua que cruza a fronteira
                if (!local && region[v] == region[u]) continue;
                relaxed++;
                long nd = d[u] + weight[g.adjEdge[i]];
                if (nd < d[v]) { d[v] = nd; q.push(Search.key(nd, v)); }
            }
            if (boundary[u])
                for (long[] c : clique.get(u)) {
                    int v = (int) c[0];
                    relaxed++;
                    long nd = d[u] + c[1];
                    if (nd < d[v]) { d[v] = nd; q.push(Search.key(nd, v)); }
                }
        }
        return new Search.Result(d[t], settled, relaxed, null);
    }
}
