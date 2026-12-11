package systemdesign.traffic.taillatency;

import java.util.Arrays;
import java.util.Random;

/** Percentis e o modelo de fan-out: a requisição termina quando a folha mais lenta (ou a k-ésima) responde. */
final class Stats {

    private Stats() {
    }

    /** Percentil por posição numa amostra já ordenada (p em 0..100). */
    static double pct(double[] sorted, double p) {
        if (sorted.length == 0) return Double.NaN;
        int i = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
    }

    static double mean(double[] a) {
        double s = 0;
        for (double x : a) s += x;
        return s / a.length;
    }

    /**
     * Para cada requisição, sorteia {@code fanout} latências de folha da amostra e devolve a latência
     * da requisição: o tempo até chegarem {@code needed} respostas (needed = fanout: esperar todas).
     * Supõe folhas independentes entre si, como se cada uma estivesse num servidor diferente.
     */
    static double[] fanout(double[] leaf, int fanout, int needed, int requests, long seed) {
        Random rnd = new Random(seed);
        double[] out = new double[requests];
        double[] buf = new double[fanout];
        for (int r = 0; r < requests; r++) {
            for (int i = 0; i < fanout; i++) buf[i] = leaf[rnd.nextInt(leaf.length)];
            if (needed == fanout) {
                double m = 0;
                for (double x : buf) m = Math.max(m, x);
                out[r] = m;
            } else {
                Arrays.sort(buf);
                out[r] = buf[needed - 1];
            }
        }
        Arrays.sort(out);
        return out;
    }

    /** Fração das requisições em que pelo menos uma folha passou de {@code threshold}. */
    static double hitSlow(double[] leaf, int fanout, double threshold, int requests, long seed) {
        Random rnd = new Random(seed);
        int hit = 0;
        for (int r = 0; r < requests; r++) {
            for (int i = 0; i < fanout; i++) {
                if (leaf[rnd.nextInt(leaf.length)] > threshold) {
                    hit++;
                    break;
                }
            }
        }
        return (double) hit / requests;
    }
}
