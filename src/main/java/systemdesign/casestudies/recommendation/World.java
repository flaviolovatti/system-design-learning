package systemdesign.casestudies.recommendation;

import java.util.Random;

/**
 * Mundo sintético da demo 98: itens com tópico, qualidade e popularidade Zipf; usuários com dois tópicos
 * favoritos (correlacionados com o segmento de cadastro); 60 dias de eventos de consumo.
 *
 * <p>Premissa central: o evento registrado é escolhido ∝ exposição × preferência. A exposição (popularidade,
 * itens em lançamento) é o que o sistema antigo mostrava; a preferência ({@link #aff}) é o que a pessoa
 * realmente quer. O clique online usa só a preferência.
 */
final class World {

    static final int T = 20;          // tópicos
    static final int I = 1200;        // itens
    static final int U = 3000;        // usuários
    static final int SEG = 5;         // segmentos de cadastro (país/faixa etária)
    static final int DAYS = 60;
    static final int EVENTS = 40;     // eventos por usuário
    static final int SPLIT_DAY = 50;  // treino: dias 0–49; teste: dias 50–59

    final int[] topic = new int[I];
    final double[] quality = new double[I];
    final double[] pop = new double[I];      // peso de exposição (Zipf)
    final int[] release = new int[I];        // dia de lançamento (0 = catálogo antigo)
    final int[] seg = new int[U];
    final int[] fav1 = new int[U], fav2 = new int[U];

    // eventos em ordem (usuário, tempo)
    final int[] evUser = new int[U * EVENTS], evItem = new int[U * EVENTS], evDay = new int[U * EVENTS];

    World(long seed) {
        Random r = new Random(seed);
        int[] rank = new int[I];
        for (int i = 0; i < I; i++) rank[i] = i;
        for (int i = I - 1; i > 0; i--) { int j = r.nextInt(i + 1); int t = rank[i]; rank[i] = rank[j]; rank[j] = t; }
        for (int i = 0; i < I; i++) {
            topic[i] = r.nextInt(T);
            quality[i] = 0.3 + 0.7 * r.nextDouble();
            pop[i] = 1.0 / Math.pow(rank[i] + 1, 0.9);
            release[i] = r.nextDouble() < 0.15 ? 5 + r.nextInt(DAYS - 5) : 0;
        }
        for (int u = 0; u < U; u++) {
            seg[u] = u % SEG;
            fav1[u] = favTopic(r, seg[u]);
            int f2;
            do { f2 = favTopic(r, seg[u]); } while (f2 == fav1[u]);
            fav2[u] = f2;
        }
        int e = 0;
        double[] w = new double[I];
        int[] days = new int[EVENTS];
        for (int u = 0; u < U; u++) {
            for (int k = 0; k < EVENTS; k++) days[k] = r.nextInt(DAYS);
            java.util.Arrays.sort(days);
            for (int k = 0; k < EVENTS; k++) {
                int d = days[k];
                double tot = 0;
                for (int i = 0; i < I; i++) { w[i] = exposure(i, d) * aff(u, i); tot += w[i]; }
                double x = r.nextDouble() * tot, acc = 0;
                int pick = I - 1;
                for (int i = 0; i < I; i++) { acc += w[i]; if (acc >= x) { pick = i; break; } }
                evUser[e] = u; evItem[e] = pick; evDay[e] = d; e++;
            }
        }
    }

    /** 70% das vezes o favorito vem dos 4 tópicos típicos do segmento. */
    private static int favTopic(Random r, int s) {
        return r.nextDouble() < 0.7 ? (s * 4 + r.nextInt(4)) % T : r.nextInt(T);
    }

    /** Exposição no dia d: popularidade, mais um impulso de lançamento (0,3) que decai em ~7 dias. */
    double exposure(int i, int d) {
        if (release[i] > d) return 0;
        return release[i] > 0 ? pop[i] + 0.3 * Math.exp(-(d - release[i]) / 7.0) : pop[i];
    }

    /** Preferência verdadeira (0..1): qualidade × encaixe no tópico. */
    double aff(int u, int i) {
        int t = topic[i];
        double m = t == fav1[u] ? 1.0 : t == fav2[u] ? 0.6 : 0.05;
        return quality[i] * m;
    }

    /** Probabilidade de clique online de um item mostrado. */
    double click(int u, int i) { return 0.5 * aff(u, i); }
}
