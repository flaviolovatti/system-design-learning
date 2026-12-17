package systemdesign.casestudies.searchengine;

import java.util.Arrays;

/**
 * Índice invertido com BM25 (k1 = 1,2, b = 0,75), sobre as páginas marcadas em {@code include}.
 * A estrutura em si está no exemplo 39; aqui ela é só uma peça do motor.
 */
final class Index {
    static final double K1 = 1.2, B = 0.75;

    final int nDocs;          // páginas indexadas
    final double avgLen;
    final int[] docLen;
    final int[][] postDoc, postTf;
    private final double[] acc;
    private final int[] touched;

    Index(Corpus c, boolean[] include) {
        docLen = new int[c.n];
        int[] df = new int[Corpus.TERM_SPACE];
        int count = 0; long total = 0;
        int[][] uniq = new int[c.n][], tfs = new int[c.n][];
        for (int d = 0; d < c.n; d++) {
            if (!include[d]) continue;
            int[] s = c.tokens[d].clone();
            Arrays.sort(s);
            int u = 0;
            for (int i = 0; i < s.length; i++) if (i == 0 || s[i] != s[i - 1]) u++;
            int[] terms = new int[u], tf = new int[u];
            int k = -1;
            for (int i = 0; i < s.length; i++) {
                if (i == 0 || s[i] != s[i - 1]) { k++; terms[k] = s[i]; }
                tf[k]++;
            }
            uniq[d] = terms; tfs[d] = tf;
            for (int t : terms) df[t]++;
            docLen[d] = s.length; total += s.length; count++;
        }
        nDocs = count; avgLen = (double) total / count;
        postDoc = new int[Corpus.TERM_SPACE][]; postTf = new int[Corpus.TERM_SPACE][];
        for (int t = 0; t < Corpus.TERM_SPACE; t++) { postDoc[t] = new int[df[t]]; postTf[t] = new int[df[t]]; }
        int[] fill = new int[Corpus.TERM_SPACE];
        for (int d = 0; d < c.n; d++) {
            if (uniq[d] == null) continue;
            for (int i = 0; i < uniq[d].length; i++) {
                int t = uniq[d][i];
                postDoc[t][fill[t]] = d; postTf[t][fill[t]] = tfs[d][i]; fill[t]++;
            }
        }
        acc = new double[c.n];
        touched = new int[c.n];
    }

    double idf(int t) {
        int df = postDoc[t].length;
        return Math.log(1 + (nDocs - df + 0.5) / (df + 0.5));
    }

    long postings() { long p = 0; for (int[] a : postDoc) p += a.length; return p; }

    int postingsOf(int[] q) { int p = 0; for (int t : q) p += postDoc[t].length; return p; }

    /**
     * Todas as páginas que casam com a consulta (OR), ordenadas por BM25 decrescente e id crescente,
     * considerando só ids menores que {@code maxDoc} (as páginas já visíveis).
     */
    Hits search(int[] q, int maxDoc) {
        int nt = 0;
        for (int t : q) {
            double w = idf(t);
            int[] pd = postDoc[t], pt = postTf[t];
            for (int i = 0; i < pd.length; i++) {
                int d = pd[i];
                if (d >= maxDoc) continue;
                if (acc[d] == 0) touched[nt++] = d;
                double tf = pt[i];
                acc[d] += w * tf * (K1 + 1) / (tf + K1 * (1 - B + B * docLen[d] / avgLen));
            }
        }
        Integer[] ord = new Integer[nt];
        for (int i = 0; i < nt; i++) ord[i] = touched[i];
        Arrays.sort(ord, (a, b) -> acc[a] != acc[b] ? Double.compare(acc[b], acc[a]) : Integer.compare(a, b));
        int[] docs = new int[nt]; double[] sc = new double[nt];
        for (int i = 0; i < nt; i++) { docs[i] = ord[i]; sc[i] = acc[ord[i]]; }
        for (int i = 0; i < nt; i++) acc[touched[i]] = 0;
        return new Hits(docs, sc);
    }

    record Hits(int[] docs, double[] scores) {
        int[] top(int k) { return Arrays.copyOf(docs, Math.min(k, docs.length)); }
    }

    /** SimHash de 64 bits sobre trincas de palavras (shingles), para achar quase-cópias. */
    static long simhash(int[] tk) {
        int[] v = new int[64];
        for (int i = 0; i + 2 < tk.length; i++) {
            long h = mix(((long) tk[i] * 1_000_003L + tk[i + 1]) * 1_000_003L + tk[i + 2]);
            for (int b = 0; b < 64; b++) v[b] += ((h >>> b) & 1) == 1 ? 1 : -1;
        }
        long s = 0;
        for (int b = 0; b < 64; b++) if (v[b] > 0) s |= 1L << b;
        return s;
    }

    /** Hash do texto inteiro, para cópias exatas. */
    static long exactHash(int[] tk) {
        long h = 1469598103934665603L;
        for (int t : tk) h = mix(h ^ t);
        return h;
    }

    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }
}
