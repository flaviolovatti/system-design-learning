package systemdesign.casestudies.urlshortener;

import java.util.Arrays;
import java.util.Random;

/**
 * Distribuição de Zipf: o item de posição k recebe tráfego proporcional a 1/k^s.
 *
 * É o formato típico de popularidade na web: poucos links recebem quase todos os cliques
 * (o link de uma campanha, um post que viralizou) e a cauda longa quase nada. É por isso
 * que um cache pequeno resolve tanto.
 */
final class Zipf {

    private final double[] cdf;
    private final Random rnd;

    Zipf(int n, double s, long seed) {
        cdf = new double[n];
        double sum = 0;
        for (int k = 1; k <= n; k++) {
            sum += 1 / Math.pow(k, s);
            cdf[k - 1] = sum;
        }
        for (int i = 0; i < n; i++) cdf[i] /= sum;
        rnd = new Random(seed);
    }

    /** Posição sorteada, de 0 (o mais popular) a n − 1. */
    int next() {
        int i = Arrays.binarySearch(cdf, rnd.nextDouble());
        return i >= 0 ? i : -i - 1;
    }

    /** Fração do tráfego que vai para os {@code top} itens mais populares. */
    double shareOfTop(int top) {
        return cdf[top - 1];
    }
}
