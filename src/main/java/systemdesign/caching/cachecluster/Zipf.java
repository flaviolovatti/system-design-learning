package systemdesign.caching.cachecluster;

import java.util.SplittableRandom;

/**
 * Popularidade Zipf: a chave de posição r (0 = a mais popular) recebe peso 1 / (r + 1)^s.
 * A CDF fica pré-calculada; cada sorteio é uma busca binária (20 passos para 1 milhão de chaves).
 */
final class Zipf {

    final int n;
    final double s;
    private final double[] cdf;

    Zipf(int n, double s) {
        this.n = n;
        this.s = s;
        cdf = new double[n];
        double sum = 0;
        for (int r = 0; r < n; r++) {
            sum += 1.0 / Math.pow(r + 1, s);
            cdf[r] = sum;
        }
        for (int r = 0; r < n; r++) cdf[r] /= sum;
    }

    /** Probabilidade da chave de posição r. */
    double p(int r) {
        return r == 0 ? cdf[0] : cdf[r] - cdf[r - 1];
    }

    /** Fração do tráfego que vai para as k chaves mais populares. */
    double top(int k) {
        return k <= 0 ? 0 : cdf[Math.min(k, n) - 1];
    }

    int sample(SplittableRandom rnd) {
        double u = rnd.nextDouble();
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
