package systemdesign.casestudies.searchengine;

import java.util.Random;

/**
 * Web sintética, sempre a mesma (semente fixa).
 *
 * <p>40 tópicos, cada um com 30 palavras próprias e 8 emprestadas do tópico vizinho (palavras ambíguas,
 * como "java" ilha × linguagem); 2.000 palavras gerais com frequência Zipf. Cada página tem qualidade,
 * autoridade (a nota de links calculada offline, como o PageRank do exemplo 91) e idade. 5% das
 * páginas são spam que repete palavras do tópico. Depois dos 4.000 originais, o crawler acha 600
 * cópias: 200 exatas e 400 quase iguais (2% das palavras trocadas).
 */
final class Corpus {
    static final int TOPICS = 40, OWN = 30, SHARED = 8, GENERAL = 2000;
    static final int TOPIC_BASE = 10_000;
    static final int TERM_SPACE = TOPIC_BASE + TOPICS * OWN;
    static final int ORIGINALS = 4000, EXACT_COPIES = 200, NEAR_COPIES = 400;

    final int n = ORIGINALS + EXACT_COPIES + NEAR_COPIES;
    final int[][] tokens = new int[n][];
    final int[] topic = new int[n], ageDays = new int[n], copyOf = new int[n];
    final double[] quality = new double[n], authority = new double[n];
    final boolean[] spam = new boolean[n], exact = new boolean[n];

    private final double[] generalCdf = cdf(GENERAL, 1.0);
    private final double[] topicCdf = cdf(OWN + SHARED, 0.6);

    Corpus(long seed) {
        Random r = new Random(seed);
        for (int d = 0; d < ORIGINALS; d++) {
            int t = r.nextInt(TOPICS);
            topic[d] = t; copyOf[d] = -1;
            boolean isSpam = r.nextDouble() < 0.05;     // spam: página curta que repete as palavras mais buscadas
            int len = isSpam ? 40 + r.nextInt(41) : 80 + r.nextInt(121);
            int[] tk = new int[len];
            if (isSpam) {
                spam[d] = true;
                for (int i = 0; i < len; i++)
                    tk[i] = r.nextDouble() < 0.6 ? topicWord(t, r.nextInt(3)) : general(r);
                quality[d] = 0.02 + 0.06 * r.nextDouble();
                authority[d] = 0.02 + 0.08 * r.nextDouble();
            } else {
                for (int i = 0; i < len; i++)
                    tk[i] = r.nextDouble() < 0.25 ? topicWord(t, sample(topicCdf, r)) : general(r);
                quality[d] = r.nextDouble();
                authority[d] = clamp(quality[d] + 0.15 * r.nextGaussian());
            }
            ageDays[d] = r.nextInt(365);
            tokens[d] = tk;
        }
        for (int c = ORIGINALS; c < n; c++) {
            int o = r.nextInt(ORIGINALS);
            copyOf[c] = o; topic[c] = topic[o]; spam[c] = spam[o]; quality[c] = quality[o];
            authority[c] = authority[o] * 0.5;            // espelhos recebem menos links
            ageDays[c] = ageDays[o];
            int[] tk = tokens[o].clone();
            if (c < ORIGINALS + EXACT_COPIES) exact[c] = true;
            else for (int i = 0; i < tk.length; i++) if (r.nextDouble() < 0.02) tk[i] = general(r);
            tokens[c] = tk;
        }
    }

    /** j-ésima palavra do vocabulário do tópico t (0..29 próprias, 30..37 do vizinho). */
    static int topicWord(int t, int j) {
        return j < OWN ? TOPIC_BASE + t * OWN + j : TOPIC_BASE + ((t + 1) % TOPICS) * OWN + (j - OWN);
    }

    int topicSample(int t, Random r) { return topicWord(t, sample(topicCdf, r)); }

    private int general(Random r) { return sample(generalCdf, r); }

    static double[] cdf(int n, double s) {
        double[] c = new double[n]; double acc = 0;
        for (int i = 0; i < n; i++) { acc += 1 / Math.pow(i + 1, s); c[i] = acc; }
        for (int i = 0; i < n; i++) c[i] /= acc;
        return c;
    }

    static int sample(double[] cdf, Random r) {
        double u = r.nextDouble();
        int lo = 0, hi = cdf.length - 1;
        while (lo < hi) { int m = (lo + hi) >>> 1; if (cdf[m] < u) lo = m + 1; else hi = m; }
        return lo;
    }

    private static double clamp(double x) { return Math.max(0, Math.min(1, x)); }
}
