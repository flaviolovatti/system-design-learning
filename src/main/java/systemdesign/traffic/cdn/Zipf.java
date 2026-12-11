package systemdesign.traffic.cdn;

import java.util.Random;

/**
 * Popularidade Zipf: o item de posição r é pedido com probabilidade proporcional a 1/r^s.
 *
 * É o formato típico do tráfego web: poucos objetos muito populares (a home, o logo, o vídeo do momento)
 * e uma cauda longa de objetos pedidos poucas vezes. Com s perto de 1, os 1% mais populares levam
 * uma fatia grande dos pedidos, mas a cauda, somada, também é grande, e é ela que derruba a taxa de acerto.
 */
final class Zipf {

    private final double[] cdf;
    private final Random rnd;

    Zipf(int n, double s, long seed) {
        cdf = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += 1.0 / Math.pow(i + 1, s);
            cdf[i] = sum;
        }
        for (int i = 0; i < n; i++) cdf[i] /= sum;
        rnd = new Random(seed);
    }

    /** Sorteia um item (0 = o mais popular). */
    int next() {
        double u = rnd.nextDouble();
        int lo = 0, hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Fração dos pedidos que vai para os {@code k} itens mais populares. */
    double shareOfTop(int k) {
        return cdf[Math.min(k, cdf.length) - 1];
    }

    int size() {
        return cdf.length;
    }
}
