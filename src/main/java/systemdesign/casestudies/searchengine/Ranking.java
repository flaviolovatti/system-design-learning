package systemdesign.casestudies.searchengine;

import java.util.Arrays;
import java.util.Random;

/**
 * Consultas, julgamentos de relevância e o ranker de segunda fase.
 *
 * <p>Relevância (o "gabarito" dos julgadores): spam e páginas de outro tópico valem 0; uma página do
 * tópico da consulta vale 1, +1 se tem qualidade ≥ 0,5 e +1 se tem menos de 90 dias. O BM25 só vê
 * as palavras; o ranker de segunda fase vê também autoridade, frescor e um classificador de tópico
 * que acerta 85% das vezes. Os pesos são fixos, como se tivessem vindo de um treino offline.
 */
final class Ranking {
    static final int QUERIES = 2000;

    final Corpus c;
    final int[][] q = new int[QUERIES][];
    final int[] qTopic = new int[QUERIES];
    final double[] popCdf = Corpus.cdf(QUERIES, 1.0);   // consulta 0 é a mais popular (Zipf)

    Ranking(Corpus c, long seed) {
        this.c = c;
        Random r = new Random(seed);
        for (int i = 0; i < QUERIES; i++) {
            int t = r.nextInt(Corpus.TOPICS);
            int len = r.nextDouble() < 0.6 ? 2 : 3;
            int[] terms = new int[len];
            for (int k = 0; k < len; k++) {
                int w;
                do { w = c.topicSample(t, r); } while (contains(terms, k, w));
                terms[k] = w;
            }
            Arrays.sort(terms);
            q[i] = terms; qTopic[i] = t;
        }
    }

    int grade(int qi, int d) {
        if (c.spam[d] || c.topic[d] != qTopic[qi]) return 0;
        return 1 + (c.quality[d] >= 0.5 ? 1 : 0) + (c.ageDays[d] < 90 ? 1 : 0);
    }

    /** NDCG@10 contra o melhor top-10 possível entre as páginas indexadas. */
    double ndcg(int qi, int[] top, boolean[] indexed) {
        double dcg = 0;
        for (int i = 0; i < Math.min(10, top.length); i++) dcg += gain(grade(qi, top[i])) / log2(i + 2);
        int[] cnt = new int[4];
        for (int d = 0; d < c.n; d++) if (indexed[d]) cnt[grade(qi, d)]++;
        double idcg = 0; int pos = 0;
        for (int g = 3; g >= 1 && pos < 10; g--)
            for (int k = 0; k < cnt[g] && pos < 10; k++, pos++) idcg += gain(g) / log2(pos + 2);
        return idcg == 0 ? 0 : dcg / idcg;
    }

    /** Segunda fase: reordena os k primeiros do BM25 com os sinais caros e devolve o top-10. */
    int[] rerank(int qi, Index.Hits h, int k) {
        int m = Math.min(k, h.docs().length);
        if (m == 0) return new int[0];
        double max = h.scores()[0];
        Integer[] ord = new Integer[m];
        double[] s = new double[m];
        for (int i = 0; i < m; i++) {
            int d = h.docs()[i];
            ord[i] = i;
            s[i] = 0.40 * h.scores()[i] / max + 0.25 * c.authority[d]
                 + 0.15 * Math.exp(-c.ageDays[d] / 90.0) + 0.20 * (topicGuess(qi, d) ? 1 : 0);
        }
        Arrays.sort(ord, (a, b) -> s[a] != s[b] ? Double.compare(s[b], s[a]) : Integer.compare(a, b));
        int[] top = new int[Math.min(10, m)];
        for (int i = 0; i < top.length; i++) top[i] = h.docs()[ord[i]];
        return top;
    }

    /** Classificador de tópico com 15% de erro, determinístico por (consulta, página). */
    boolean topicGuess(int qi, int d) {
        boolean truth = c.topic[d] == qTopic[qi];
        double u = (Index.mix(qi * 1_000_003L + d) >>> 11) / (double) (1L << 53);
        return u < 0.15 != truth;
    }

    int sampleQuery(Random r) { return Corpus.sample(popCdf, r); }

    static double gain(int g) { return (1 << g) - 1; }

    static double log2(double x) { return Math.log(x) / Math.log(2); }

    private static boolean contains(int[] a, int n, int v) {
        for (int i = 0; i < n; i++) if (a[i] == v) return true;
        return false;
    }
}
