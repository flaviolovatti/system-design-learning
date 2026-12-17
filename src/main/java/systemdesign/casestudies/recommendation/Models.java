package systemdesign.casestudies.recommendation;

import java.util.Arrays;
import java.util.Random;

/**
 * Divisão treino/teste, geradores de candidatos (populares, co-ocorrência item-item, fatoração de matriz
 * BPR, conteúdo por tópico), ranker linear e métricas (recall@k, NDCG@k).
 */
final class Models {

    private Models() {
    }

    // ------------------------------------------------------------------ divisão
    static final class Split {
        final int[][] train;   // itens de treino de cada usuário, em ordem de tempo
        final int[][] test;    // itens de teste ainda não vistos no treino
        final boolean[][] seen;
        final int[] count = new int[World.I];

        Split(World w, boolean[] isTrain) {
            int[][] tr = new int[World.U][], te = new int[World.U][];
            seen = new boolean[World.U][World.I];
            for (int u = 0; u < World.U; u++) {
                int[] a = new int[World.EVENTS], b = new int[World.EVENTS];
                int na = 0, nb = 0;
                for (int k = 0; k < World.EVENTS; k++) {
                    int e = u * World.EVENTS + k, i = w.evItem[e];
                    if (isTrain[e]) { a[na++] = i; seen[u][i] = true; count[i]++; }
                }
                for (int k = 0; k < World.EVENTS; k++) {
                    int e = u * World.EVENTS + k, i = w.evItem[e];
                    if (!isTrain[e] && !seen[u][i] && !contains(b, nb, i)) b[nb++] = i;
                }
                tr[u] = Arrays.copyOf(a, na);
                te[u] = Arrays.copyOf(b, nb);
            }
            train = tr; test = te;
        }

        static Split temporal(World w) {
            boolean[] t = new boolean[w.evDay.length];
            for (int e = 0; e < t.length; e++) t[e] = w.evDay[e] < World.SPLIT_DAY;
            return new Split(w, t);
        }

        /** Mesma fração de treino da divisão temporal, mas sorteada: o futuro vaza para o treino. */
        static Split random(World w, long seed) {
            boolean[] tmp = new boolean[w.evDay.length];
            int ntr = 0;
            for (int e = 0; e < tmp.length; e++) if (w.evDay[e] < World.SPLIT_DAY) ntr++;
            double frac = ntr / (double) tmp.length;
            Random r = new Random(seed);
            for (int e = 0; e < tmp.length; e++) tmp[e] = r.nextDouble() < frac;
            return new Split(w, tmp);
        }
    }

    static boolean contains(int[] a, int n, int x) {
        for (int k = 0; k < n; k++) if (a[k] == x) return true;
        return false;
    }

    // ------------------------------------------------------------------ geradores
    static double[] popular(Split s, int u) {
        double[] sc = new double[World.I];
        for (int i = 0; i < World.I; i++) sc[i] = s.count[i];
        return sc;
    }

    /** Co-ocorrência normalizada (cosseno) a partir dos últimos 10 itens do usuário. */
    static final class Cooc {
        final float[][] m = new float[World.I][World.I];
        final int[] n = new int[World.I];

        Cooc(Split s) {
            boolean[] mark = new boolean[World.I];
            int[] uniq = new int[World.EVENTS];
            for (int u = 0; u < World.U; u++) {
                int k = 0;
                for (int i : s.train[u]) if (!mark[i]) { mark[i] = true; uniq[k++] = i; }
                for (int a = 0; a < k; a++) {
                    n[uniq[a]]++;
                    for (int b = 0; b < k; b++) if (a != b) m[uniq[a]][uniq[b]]++;
                }
                for (int a = 0; a < k; a++) mark[uniq[a]] = false;
            }
        }

        double[] score(int[] hist) {
            double[] sc = new double[World.I];
            int from = Math.max(0, hist.length - 10);
            for (int h = from; h < hist.length; h++) {
                int j = hist[h];
                if (n[j] == 0) continue;
                for (int i = 0; i < World.I; i++) if (n[i] > 0 && m[j][i] > 0) sc[i] += m[j][i] / Math.sqrt((double) n[j] * n[i]);
            }
            return sc;
        }
    }

    /** Fatoração de matriz para feedback implícito, treinada com BPR (par positivo × negativo). */
    static final class Mf {
        static final int K = 16;
        final double[][] p = new double[World.U][K], q = new double[World.I][K];

        Mf(Split s, long seed, int epochs) {
            Random r = new Random(seed);
            for (double[] v : p) for (int k = 0; k < K; k++) v[k] = 0.1 * (r.nextDouble() - 0.5);
            for (double[] v : q) for (int k = 0; k < K; k++) v[k] = 0.1 * (r.nextDouble() - 0.5);
            int tot = 0;
            for (int[] t : s.train) tot += t.length;
            int[] eu = new int[tot], ei = new int[tot];
            int e = 0;
            for (int u = 0; u < World.U; u++) for (int i : s.train[u]) { eu[e] = u; ei[e] = i; e++; }
            double lr = 0.05, reg = 0.01;
            for (int ep = 0; ep < epochs; ep++) {
                for (int x = 0; x < tot; x++) {
                    int idx = r.nextInt(tot), u = eu[idx], i = ei[idx], j;
                    do { j = r.nextInt(World.I); } while (s.seen[u][j]);
                    double d = 0;
                    for (int k = 0; k < K; k++) d += p[u][k] * (q[i][k] - q[j][k]);
                    double g = 1.0 / (1.0 + Math.exp(d));
                    for (int k = 0; k < K; k++) {
                        double pu = p[u][k], qi = q[i][k], qj = q[j][k];
                        p[u][k] += lr * (g * (qi - qj) - reg * pu);
                        q[i][k] += lr * (g * pu - reg * qi);
                        q[j][k] += lr * (-g * pu - reg * qj);
                    }
                }
            }
        }

        double[] score(int u) {
            double[] sc = new double[World.I];
            for (int i = 0; i < World.I; i++) sc[i] = dot(p[u], q[i]);
            return sc;
        }
    }

    static double dot(double[] a, double[] b) {
        double d = 0;
        for (int k = 0; k < a.length; k++) d += a[k] * b[k];
        return d;
    }

    /** Perfil de tópicos do histórico: só atributos do item, então enxerga item novo sem nenhum consumo. */
    static double[] profile(World w, int[] hist) {
        double[] pr = new double[World.T];
        for (int i : hist) pr[w.topic[i]] += 1.0 / hist.length;
        return pr;
    }

    static double[] content(World w, double[] prof, Split s) {
        double[] sc = new double[World.I];
        for (int i = 0; i < World.I; i++) sc[i] = prof[w.topic[i]] + 1e-4 * Math.log1p(s.count[i]);
        return sc;
    }

    // ------------------------------------------------------------------ seleção e métricas
    /** Top-k sem os itens vistos; empate pelo menor índice (determinístico). */
    static int[] topK(double[] sc, boolean[] seen, int k) {
        int[] out = new int[k];
        int n = 0;
        for (int i = 0; i < sc.length; i++) {
            if (seen != null && seen[i]) continue;
            if (n == k && !(sc[i] > sc[out[k - 1]])) continue;   // empate: fica o de menor índice
            int pos = n < k ? n++ : k - 1;
            while (pos > 0 && sc[i] > sc[out[pos - 1]]) { out[pos] = out[pos - 1]; pos--; }
            out[pos] = i;
        }
        return n == k ? out : Arrays.copyOf(out, n);
    }

    static double recall(int[] rec, int[] test) {
        if (test.length == 0) return 0;
        int h = 0;
        for (int i : rec) if (contains(test, test.length, i)) h++;
        return h / (double) test.length;
    }

    static double ndcg(int[] rec, int[] test, int k) {
        if (test.length == 0) return 0;
        double dcg = 0, ideal = 0;
        for (int x = 0; x < Math.min(k, rec.length); x++) if (contains(test, test.length, rec[x])) dcg += 1 / log2(x + 2);
        for (int x = 0; x < Math.min(k, test.length); x++) ideal += 1 / log2(x + 2);
        return dcg / ideal;
    }

    static double log2(double x) { return Math.log(x) / Math.log(2); }
}
