package systemdesign.storage.vectorsearch;

import java.util.Random;
import java.util.function.IntPredicate;

/**
 * HNSW (Hierarchical Navigable Small World, Malkov e Yashunin, 2016).
 *
 * Um grafo em camadas, como uma skip list feita de grafos:
 *  - cada vetor entra na camada 0 e, com probabilidade decrescente, também nas de cima
 *    (nível = ⌊−ln(U)·mL⌋, mL = 1/ln M): a camada de cima tem poucos nós e arestas longas;
 *  - em cada camada, cada nó guarda até M vizinhos (2M na camada 0);
 *  - a busca começa no ponto de entrada da camada mais alta, anda gulosamente até o nó mais
 *    próximo da consulta, desce uma camada e repete; na camada 0 faz uma busca em largura
 *    limitada a {@code efSearch} candidatos.
 *
 * Parâmetros: M (vizinhos por nó: mais memória e recall), efConstruction (qualidade do grafo,
 * tempo de construção) e efSearch (recall × custo de cada consulta, ajustável sem reconstruir).
 *
 * Os vizinhos são escolhidos pela heurística do artigo: um candidato só entra se estiver mais
 * perto do nó novo do que de qualquer vizinho já escolhido. Isso mantém arestas em várias
 * direções e liga os grupos de vetores entre si.
 */
final class Hnsw {

    final float[][] data;
    final int m;
    final int maxM0;
    final int efConstruction;
    private final double mL;
    private final Random rnd;
    /** links[nó][nível] = {quantidade, vizinho1, vizinho2, ...} */
    private final int[][][] links;
    private final int[] level;
    private int entry = -1;
    private int maxLevel = -1;
    private final int[] visitedTag;
    private int epoch;
    long distances;

    Hnsw(float[][] data, int m, int efConstruction, long seed) {
        this.data = data;
        this.m = m;
        this.maxM0 = 2 * m;
        this.efConstruction = efConstruction;
        this.mL = 1 / Math.log(m);
        this.rnd = new Random(seed);
        this.links = new int[data.length][][];
        this.level = new int[data.length];
        this.visitedTag = new int[data.length];
    }

    void build() {
        for (int i = 0; i < data.length; i++) insert(i);
    }

    private float dist(float[] q, int node) {
        distances++;
        return Vectors.l2(q, data[node]);
    }

    private int maxM(int lvl) {
        return lvl == 0 ? maxM0 : m;
    }

    void insert(int id) {
        int l = (int) Math.floor(-Math.log(1 - rnd.nextDouble()) * mL);
        level[id] = l;
        links[id] = new int[l + 1][];
        for (int i = 0; i <= l; i++) links[id][i] = new int[maxM(i) + 2];
        if (entry < 0) {
            entry = id;
            maxLevel = l;
            return;
        }
        float[] q = data[id];
        int cur = entry;
        float curD = dist(q, cur);
        for (int lc = maxLevel; lc > l; lc--) {        // descida gulosa pelas camadas acima do nível do nó
            boolean changed = true;
            while (changed) {
                changed = false;
                int[] nb = links[cur][lc];
                for (int i = 1; i <= nb[0]; i++) {
                    float d = dist(q, nb[i]);
                    if (d < curD) { curD = d; cur = nb[i]; changed = true; }
                }
            }
        }
        for (int lc = Math.min(l, maxLevel); lc >= 0; lc--) {
            Heap w = searchLayer(q, cur, curD, efConstruction, lc, null);
            int n = w.size();
            int[] cand = new int[n];
            float[] candD = new float[n];
            for (int i = n - 1; i >= 0; i--) { cand[i] = w.topId(); candD[i] = w.topDist(); w.pop(); }
            cur = cand[0];
            curD = candD[0];
            int[] chosen = selectHeuristic(cand, candD, m);
            int[] mine = links[id][lc];
            for (int nb : chosen) {
                mine[++mine[0]] = nb;
                addLink(nb, id, lc);
            }
        }
        if (l > maxLevel) {
            maxLevel = l;
            entry = id;
        }
    }

    /** Heurística de seleção: candidatos em ordem crescente de distância ao nó base. */
    private int[] selectHeuristic(int[] cand, float[] candD, int limit) {
        int[] out = new int[Math.min(limit, cand.length)];
        int k = 0;
        for (int i = 0; i < cand.length && k < limit; i++) {
            boolean good = true;
            for (int j = 0; j < k; j++) {
                if (Vectors.l2(data[cand[i]], data[out[j]]) < candD[i]) { good = false; break; }
            }
            if (good) out[k++] = cand[i];
        }
        return java.util.Arrays.copyOf(out, k);
    }

    private void addLink(int node, int newNb, int lvl) {
        int[] nb = links[node][lvl];
        int cap = maxM(lvl);
        if (nb[0] < cap) {
            nb[++nb[0]] = newNb;
            return;
        }
        // lista cheia: junta o novo e poda de volta para cap vizinhos com a mesma heurística
        int n = nb[0] + 1;
        int[] cand = new int[n];
        float[] candD = new float[n];
        for (int i = 0; i < nb[0]; i++) cand[i] = nb[i + 1];
        cand[n - 1] = newNb;
        for (int i = 0; i < n; i++) candD[i] = Vectors.l2(data[node], data[cand[i]]);
        sortByDist(cand, candD);
        int[] kept = selectHeuristic(cand, candD, cap);
        nb[0] = kept.length;
        System.arraycopy(kept, 0, nb, 1, kept.length);
    }

    private static void sortByDist(int[] ids, float[] d) {
        for (int i = 1; i < ids.length; i++) {
            int id = ids[i];
            float x = d[i];
            int j = i - 1;
            while (j >= 0 && d[j] > x) { d[j + 1] = d[j]; ids[j + 1] = ids[j]; j--; }
            d[j + 1] = x;
            ids[j + 1] = id;
        }
    }

    /**
     * Busca em largura limitada numa camada. Devolve um max-heap com até ef resultados.
     * Com {@code accept}, nós recusados continuam sendo atravessados (são caminho), mas não
     * entram nos resultados: é o filtro "durante a travessia".
     */
    private Heap searchLayer(float[] q, int start, float startD, int ef, int lvl, IntPredicate accept) {
        epoch++;
        Heap cand = new Heap(false);
        Heap res = new Heap(true);
        visitedTag[start] = epoch;
        cand.push(startD, start);
        if (accept == null || accept.test(start)) res.push(startD, start);
        while (cand.size() > 0) {
            float cd = cand.topDist();
            int c = cand.topId();
            if (res.size() >= ef && cd > res.topDist()) break;
            cand.pop();
            int[] nb = links[c][lvl];
            for (int i = 1; i <= nb[0]; i++) {
                int e = nb[i];
                if (visitedTag[e] == epoch) continue;
                visitedTag[e] = epoch;
                float d = dist(q, e);
                if (res.size() < ef || d < res.topDist()) {
                    cand.push(d, e);
                    if (accept == null || accept.test(e)) {
                        res.push(d, e);
                        if (res.size() > ef) res.pop();
                    }
                }
            }
        }
        return res;
    }

    int[] search(float[] q, int k, int ef, IntPredicate accept) {
        int cur = entry;
        float curD = dist(q, cur);
        for (int lc = maxLevel; lc > 0; lc--) {
            boolean changed = true;
            while (changed) {
                changed = false;
                int[] nb = links[cur][lc];
                for (int i = 1; i <= nb[0]; i++) {
                    float d = dist(q, nb[i]);
                    if (d < curD) { curD = d; cur = nb[i]; changed = true; }
                }
            }
        }
        Heap res = searchLayer(q, cur, curD, Math.max(ef, k), 0, accept);
        while (res.size() > k) res.pop();
        return res.drainAscending();
    }

    long edges() {
        long e = 0;
        for (int[][] l : links) for (int[] nb : l) e += nb[0];
        return e;
    }

    int maxLevel() {
        return maxLevel;
    }

    int nodesAtLevel(int lvl) {
        int c = 0;
        for (int l : level) if (l >= lvl) c++;
        return c;
    }
}
