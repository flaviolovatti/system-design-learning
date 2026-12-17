package systemdesign.storage.queryoptimizer;

import java.util.Arrays;

/**
 * O que um ANALYZE guarda de uma coluna, a partir de uma amostra de 300 × alvo linhas
 * (default_statistics_target = 100 → 30.000 linhas): ndistinct estimado, lista de valores
 * mais comuns (MCV), histograma equi-depth com o resto e a correlação entre a ordem física
 * e a ordem dos valores. Regras simplificadas do analyze.c / selfuncs.c.
 */
final class Stats {
    static final double DEFAULT_EQ = 0.005;          // DEFAULT_EQ_SEL
    static final double DEFAULT_INEQ = 1.0 / 3.0;    // DEFAULT_INEQ_SEL
    static final double DEFAULT_RANGE = 0.005;       // DEFAULT_RANGE_INEQ_SEL

    final double rows;        // reltuples no momento do ANALYZE
    final double ndistinct;
    final int[] mcv;
    final double[] mcvFreq;
    final double mcvSum;
    final int[] hist;         // fronteiras do histograma (alvo + 1 valores)
    final double corr;        // arredondada para 4 casas
    final int min, max;
    final int sampleDistinct;

    private Stats(double rows, double ndistinct, int[] mcv, double[] mcvFreq, int[] hist, double corr, int min, int max, int sd) {
        this.rows = rows;
        this.ndistinct = ndistinct;
        this.mcv = mcv;
        this.mcvFreq = mcvFreq;
        double s = 0;
        for (double f : mcvFreq) s += f;
        this.mcvSum = s;
        this.hist = hist;
        this.corr = corr;
        this.min = min;
        this.max = max;
        this.sampleDistinct = sd;
    }

    /** ANALYZE das primeiras {@code rows} linhas de {@code col}. */
    static Stats analyze(int[] col, int rows, int target, long seed) {
        int n = Math.min(rows, 300 * target);
        int[] ids = sample(rows, n, seed);
        int[] v = new int[n];
        for (int i = 0; i < n; i++) v[i] = col[ids[i]];
        // correlação: posição física (ids já em ordem) × posição na ordem dos valores
        long[] byVal = new long[n];
        for (int i = 0; i < n; i++) byVal[i] = ((long) v[i] << 32) | i;
        Arrays.sort(byVal);
        double mean = (n - 1) / 2.0, sxy = 0, sxx = 0;
        for (int r = 0; r < n; r++) {
            int phys = (int) byVal[r];
            sxy += (phys - mean) * (r - mean);
            sxx += (r - mean) * (r - mean);
        }
        double corr = Math.round(sxy / sxx * 10000) / 10000.0;
        int[] sorted = v.clone();
        Arrays.sort(sorted);
        // valores distintos e contagens
        int d = 0, f1 = 0;
        int[] vals = new int[n], cnt = new int[n];
        for (int i = 0; i < n; ) {
            int j = i;
            while (j < n && sorted[j] == sorted[i]) j++;
            vals[d] = sorted[i];
            cnt[d] = j - i;
            if (j - i == 1) f1++;
            d++;
            i = j;
        }
        double nd;
        if (n == rows) nd = d;
        else if (f1 == d) nd = rows;                       // tudo único na amostra: assume único na tabela
        else nd = n * (double) d / (n - f1 + f1 * (double) n / rows); // Haas-Stokes (Duj1)
        nd = Math.max(d, Math.min(rows, nd));
        nd = Math.round(nd);
        // MCV: valores bem acima da média (simplificação da regra do Postgres), até target valores
        double avg = n / nd;
        Integer[] order = new Integer[d];
        for (int i = 0; i < d; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> cnt[b] != cnt[a] ? Integer.compare(cnt[b], cnt[a]) : Integer.compare(vals[a], vals[b]));
        boolean complete = d == nd && d <= target;
        int m = 0;
        int[] mv = new int[Math.min(d, target)];
        double[] mf = new double[mv.length];
        for (int k = 0; k < d && m < target; k++) {
            int i = order[k];
            if (complete || (cnt[i] >= 2 && cnt[i] > 1.25 * avg)) {
                mv[m] = vals[i];
                mf[m] = cnt[i] / (double) n;
                m++;
            } else break;
        }
        mv = Arrays.copyOf(mv, m);
        mf = Arrays.copyOf(mf, m);
        // histograma equi-depth com o que não está na MCV
        int[] mvSorted = mv.clone();
        Arrays.sort(mvSorted);
        int[] rest = new int[n];
        int r = 0;
        for (int x : sorted) if (Arrays.binarySearch(mvSorted, x) < 0) rest[r++] = x;
        int[] hist;
        if (r >= 2) {
            int b = Math.min(target, r - 1);
            hist = new int[b + 1];
            for (int i = 0; i <= b; i++) hist[i] = rest[(int) ((long) i * (r - 1) / b)];
        } else hist = new int[0];
        return new Stats(rows, nd, mv, mf, hist, corr, sorted[0], sorted[n - 1], d);
    }

    /** Amostra sem reposição de n linhas entre [0, rows), devolvida em ordem física. */
    static int[] sample(int rows, int n, long seed) {
        if (n == rows) {
            int[] all = new int[rows];
            for (int i = 0; i < rows; i++) all[i] = i;
            return all;
        }
        Rng rng = new Rng(seed);
        int[] res = new int[n];
        for (int i = 0; i < n; i++) res[i] = i;
        for (int i = n; i < rows; i++) {          // reservatório (algoritmo R)
            int j = (int) Long.remainderUnsigned(rng.next(), i + 1);
            if (j < n) res[j] = i;
        }
        Arrays.sort(res);
        return res;
    }

    double eq(int x) {
        for (int i = 0; i < mcv.length; i++) if (mcv[i] == x) return mcvFreq[i];
        if (ndistinct <= mcv.length) return 0;
        double s = (1 - mcvSum) / (ndistinct - mcv.length);
        if (mcv.length > 0) s = Math.min(s, mcvFreq[mcv.length - 1]);
        return s;
    }

    /** Seletividade de col &lt; x. */
    double lt(int x) {
        double s = 0;
        for (int i = 0; i < mcv.length; i++) if (mcv[i] < x) s += mcvFreq[i];
        return s + histFraction(x) * (1 - mcvSum);
    }

    double ge(int x) {
        return 1 - lt(x);
    }

    double gt(int x) {
        return 1 - lt(x + 1);
    }

    /** Fração do histograma abaixo de x, com interpolação linear dentro do balde. */
    double histFraction(int x) {
        int b = hist.length - 1;
        if (b < 1) return 0;
        if (x <= hist[0]) return 0;
        if (x > hist[b]) return 1;
        for (int i = 0; i < b; i++) {
            if (x <= hist[i + 1]) {
                double lo = hist[i], hi = hist[i + 1];
                double within = hi > lo ? (x - lo) / (hi - lo) : 0.5;
                return (i + within) / b;
            }
        }
        return 1;
    }

    /** Modelo "uniforme": só min, max e ndistinct. */
    double uniformEq() {
        return 1.0 / ndistinct;
    }

    double uniformLt(int x) {
        if (x <= min) return 0;
        if (x > max) return 1;
        return (x - min) / (double) (max - min + 1);
    }
}
