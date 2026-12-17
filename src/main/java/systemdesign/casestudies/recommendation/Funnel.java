package systemdesign.casestudies.recommendation;

import java.util.Arrays;

/**
 * O funil de serviço: quatro geradores de candidatos (100 cada) → união → ranker linear sobre
 * características padronizadas → regras de negócio (já visto, diversidade).
 */
final class Funnel {

    static final int CAND = 100;
    static final String[] GEN = {"populares", "co-ocorrência", "fatoração (BPR)", "conteúdo"};
    static final String[] FEAT = {"fatoração", "co-ocorrência", "afinidade de tópico", "log da popularidade"};
    /** Pesos do ranker (fatoração, co-ocorrência, afinidade de tópico, log da popularidade), ajustados em {@link #fit}. */
    final double[] W = {1.0, 1.0, 1.0, 1.0};

    final World w;
    final Models.Split s;
    final Models.Cooc cooc;
    final Models.Mf mf;
    // estatísticas de treino de cada característica (média, desvio), usadas no serviço
    final double[] mean = new double[4], sd = new double[4];

    Funnel(World w, Models.Split s, long seed) {
        this.w = w; this.s = s;
        cooc = new Models.Cooc(s);
        mf = new Models.Mf(s, seed, 20);
        // estatísticas das características sobre os candidatos de 300 usuários
        double[] sum = new double[4], sq = new double[4];
        int n = 0;
        for (int u = 0; u < 300; u++) {
            Cands c = candidates(u, s.train[u]);
            for (int x = 0; x < c.items.length; x++) {
                double[] f = c.feat[x];
                for (int k = 0; k < 4; k++) { sum[k] += f[k]; sq[k] += f[k] * f[k]; }
                n++;
            }
        }
        for (int k = 0; k < 4; k++) { mean[k] = sum[k] / n; sd[k] = Math.sqrt(Math.max(1e-12, sq[k] / n - mean[k] * mean[k])); }
    }

    /**
     * "Treino" do ranker: busca em grade dos pesos maximizando o NDCG@10 em usuários de validação
     * (fora da avaliação). Pesos em {0; 0,25; 0,5; 1; 2}, com a afinidade de tópico fixa em 1.
     */
    double fit(int[] val) {
        Cands[] cs = new Cands[val.length];
        for (int x = 0; x < val.length; x++) cs[x] = candidates(val[x], s.train[val[x]]);
        double[] grid = {0, 0.25, 0.5, 1, 2};
        double best = -1;
        double[] bw = W.clone();
        for (double a : grid) for (double b : grid) for (double d : grid) {
            W[0] = a; W[1] = b; W[2] = 1; W[3] = d;
            double nd = 0;
            for (int x = 0; x < val.length; x++) nd += Models.ndcg(head(rank(cs[x], false), 10), s.test[val[x]], 10);
            if (nd > best + 1e-12) { best = nd; bw = W.clone(); }
        }
        System.arraycopy(bw, 0, W, 0, 4);
        return best / val.length;
    }

    static final class Cands {
        int[][] perGen = new int[4][];
        int[] items;
        double[][] feat;
    }

    Cands candidates(int u, int[] hist) {
        Cands c = new Cands();
        boolean[] seen = s.seen[u];
        double[] sp = Models.popular(s, u), sc = cooc.score(hist), sm = mf.score(u);
        double[] prof = Models.profile(w, hist.length == 0 ? new int[0] : hist);
        double[] st = hist.length == 0 ? new double[World.I] : Models.content(w, prof, s);
        double[][] all = {sp, sc, sm, st};
        boolean[] in = new boolean[World.I];
        int[] u1 = new int[4 * CAND];
        int m = 0;
        for (int g = 0; g < 4; g++) {
            c.perGen[g] = Models.topK(all[g], seen, CAND);
            for (int i : c.perGen[g]) if (!in[i]) { in[i] = true; u1[m++] = i; }
        }
        Arrays.sort(u1, 0, m);
        c.items = Arrays.copyOf(u1, m);
        c.feat = new double[m][];
        for (int x = 0; x < m; x++) {
            int i = c.items[x];
            c.feat[x] = new double[] {sm[i], sc[i], hist.length == 0 ? 0 : prof[w.topic[i]], Math.log1p(s.count[i])};
        }
        return c;
    }

    /** Ordena os candidatos pelo ranker. {@code skew} manda a popularidade crua, como o bug de serviço do cenário 5. */
    int[] rank(Cands c, boolean skew) {
        int m = c.items.length;
        double[] sc = new double[m];
        for (int x = 0; x < m; x++) {
            double[] f = c.feat[x];
            double tot = 0;
            for (int k = 0; k < 4; k++) {
                double v = (k == 3 && skew) ? Math.expm1(f[3]) : f[k];
                tot += W[k] * (v - mean[k]) / sd[k];
            }
            sc[x] = tot;
        }
        Integer[] idx = new Integer[m];
        for (int x = 0; x < m; x++) idx[x] = x;
        Arrays.sort(idx, (a, b) -> sc[a] != sc[b] ? Double.compare(sc[b], sc[a]) : Integer.compare(c.items[a], c.items[b]));
        int[] out = new int[m];
        for (int x = 0; x < m; x++) out[x] = c.items[idx[x]];
        return out;
    }

    /** Re-ranking com regra de negócio: no máximo {@code cap} itens do mesmo tópico no top-10. */
    int[] diversify(int[] ranked, int cap, int k) {
        int[] out = new int[k], per = new int[World.T];
        boolean[] used = new boolean[ranked.length];
        int n = 0;
        for (int x = 0; x < ranked.length && n < k; x++) {
            int t = w.topic[ranked[x]];
            if (per[t] < cap) { per[t]++; out[n++] = ranked[x]; used[x] = true; }
        }
        for (int x = 0; x < ranked.length && n < k; x++) if (!used[x]) out[n++] = ranked[x];
        return n == k ? out : Arrays.copyOf(out, n);
    }

    static int[] head(int[] a, int k) { return Arrays.copyOf(a, Math.min(k, a.length)); }
}
