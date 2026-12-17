package systemdesign.resilience.chaos;

import java.util.Arrays;
import java.util.SplittableRandom;

/**
 * Cache na frente do catálogo, segundo a segundo, e o que acontece quando ele reinicia vazio.
 *
 * <p>Premissas declaradas: 100.000 produtos com popularidade Zipf (s = 1); 2.000 leituras/s; TTL de 300 s;
 * TTL com ±30 s de jitter; o banco atende no máximo 400 leituras/s e recusa o excedente. Sem single-flight, o preenchimento de uma chave só
 * fica visível no segundo seguinte (as misses concorrentes do mesmo segundo vão todas ao banco); com single-flight,
 * as misses de uma chave no mesmo segundo esperam a primeira.
 */
final class ColdCache {

    static final int KEYS = 100_000, RATE = 2000, TTL = 300, DB_CAP = 400, WARM = 900, T = 600;

    enum Variant {
        BASELINE("sem falha (referência)"), COLD("1 nó reinicia vazio"), ONE_OF_THREE("3 nós, perde 1 (1/3 das chaves)"),
        SINGLE_FLIGHT("1 nó vazio + single-flight"), SNAPSHOT("1 nó vazio + aquece as 5.000 mais lidas");
        final String label;
        Variant(String l) { label = l; }
    }

    static final double[] CDF = new double[KEYS];
    static {
        double s = 0;
        for (int k = 0; k < KEYS; k++) { s += 1.0 / (k + 1); CDF[k] = s; }
        for (int k = 0; k < KEYS; k++) CDF[k] /= s;
    }

    static int sample(SplittableRandom r) {
        int i = Arrays.binarySearch(CDF, r.nextDouble());
        return i >= 0 ? i : Math.min(KEYS - 1, -i - 1);
    }

    /** TTL de 300 s com ±30 s de jitter por chave (determinístico), para as expirações não virem em ondas. */
    static int ttl(int k) { return TTL - 30 + Math.floorMod(k * 0x9E3779B1, 61); }

    final Variant v;
    final int[] hits = new int[T], errors = new int[T], dbLoad = new int[T];
    double steadyHit;

    ColdCache(Variant v) { this.v = v; }

    ColdCache run() {
        SplittableRandom r = new SplittableRandom(2024);
        int[] exp = new int[KEYS]; // segundo em que a entrada expira; 0 = ausente
        int[] seen = new int[KEYS];
        long wh = 0, wn = 0;
        for (int t = 1; t <= WARM + T; t++) {
            if (t == WARM + 1) {
                if (v == Variant.COLD || v == Variant.SINGLE_FLIGHT || v == Variant.SNAPSHOT) Arrays.fill(exp, 0);
                if (v == Variant.ONE_OF_THREE) for (int k = 0; k < KEYS; k++) if (Math.floorMod(k * 0x9E3779B1, 3) == 0) exp[k] = 0;
                if (v == Variant.SNAPSHOT) for (int k = 0; k < 5000; k++) exp[k] = t + ttl(k);
            }
            int db = 0, h = 0, err = 0;
            int nFilled = 0;
            int[] fillBuf = new int[RATE];
            for (int i = 0; i < RATE; i++) {
                int k = sample(r);
                if (exp[k] > t) { h++; continue; }
                if (v == Variant.SINGLE_FLIGHT && t > WARM && seen[k] == t) {
                    // espera a primeira miss da chave neste segundo
                    if (exp[k] == -t) err++; else h++;
                    continue;
                }
                seen[k] = t;
                if (db < DB_CAP) {
                    db++;
                    fillBuf[nFilled++] = k;
                    if (v == Variant.SINGLE_FLIGHT && t > WARM) exp[k] = t + ttl(k);
                } else {
                    err++;
                    if (v == Variant.SINGLE_FLIGHT && t > WARM) exp[k] = -t;
                }
            }
            for (int j = 0; j < nFilled; j++) exp[fillBuf[j]] = t + ttl(fillBuf[j]);
            if (t > WARM) {
                hits[t - WARM - 1] = h; errors[t - WARM - 1] = err; dbLoad[t - WARM - 1] = db;
            } else if (t > WARM - 300) { wh += h; wn += RATE; }
        }
        steadyHit = (double) wh / wn;
        return this;
    }

    long errorsIn(int a, int b) { long s = 0; for (int t = a; t < b; t++) s += errors[t]; return s; }

    double hitIn(int a, int b) { long s = 0; for (int t = a; t < b; t++) s += hits[t]; return (double) s / ((long) RATE * (b - a)); }

    /** Segundo a partir do qual há 30 s seguidos sem erro; -1 se nunca. */
    int quietAfter() {
        int run = 0;
        for (int t = 0; t < T; t++) {
            run = errors[t] == 0 ? run + 1 : 0;
            if (run == 30) return t - 29;
        }
        return -1;
    }
}
