package systemdesign.caching.tinylfu;

import java.util.Random;

/**
 * Traços sintéticos de acesso (sequências de chaves), todos determinísticos para uma semente.
 *
 *  - zipf: popularidade estável em lei de potência; poucas chaves recebem a maior parte dos acessos.
 *  - scanMisturado: o mesmo Zipf com 200 mil chaves frias intercaladas (um relatório lendo tudo uma vez).
 *  - popularidadeMuda: o ranking de popularidade é embaralhado a cada fase (o que era quente esfria).
 *  - oneHitWonders: metade dos acessos é a chaves que nunca mais aparecem.
 *  - rajadas: chaves novas acessadas algumas vezes em sequência e depois esquecidas (premia recência).
 */
final class Traces {

    private Traces() {
    }

    /** Amostrador Zipf por CDF acumulada e busca binária: rank 0 é o mais popular. */
    static final class Zipf {
        private final double[] cdf;

        Zipf(int n, double s) {
            cdf = new double[n];
            double sum = 0;
            for (int i = 0; i < n; i++) {
                sum += 1.0 / Math.pow(i + 1, s);
                cdf[i] = sum;
            }
            for (int i = 0; i < n; i++) cdf[i] /= sum;
        }

        int next(Random rnd) {
            double u = rnd.nextDouble();
            int lo = 0, hi = cdf.length - 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (cdf[mid] < u) lo = mid + 1; else hi = mid;
            }
            return lo;
        }
    }

    static long[] zipf(int keys, double s, int length, long seed) {
        Zipf z = new Zipf(keys, s);
        Random rnd = new Random(seed);
        long[] t = new long[length];
        for (int i = 0; i < length; i++) t[i] = z.next(rnd);
        return t;
    }

    /** {@code phases} fases; em cada uma, o rank r vira uma chave diferente (permutação aleatória). */
    static long[] popularidadeMuda(int keys, double s, int perPhase, int phases, long seed) {
        Zipf z = new Zipf(keys, s);
        Random rnd = new Random(seed);
        long[] t = new long[perPhase * phases];
        for (int p = 0; p < phases; p++) {
            int[] perm = new int[keys];
            for (int i = 0; i < keys; i++) perm[i] = i;
            for (int i = keys - 1; i > 0; i--) {
                int j = rnd.nextInt(i + 1);
                int tmp = perm[i]; perm[i] = perm[j]; perm[j] = tmp;
            }
            for (int i = 0; i < perPhase; i++) t[p * perPhase + i] = perm[z.next(rnd)];
        }
        return t;
    }

    /** Mistura: com probabilidade {@code fracUnicas}, uma chave nova que nunca se repete; senão, Zipf. */
    static long[] oneHitWonders(int keys, double s, int length, double fracUnicas, long seed) {
        Zipf z = new Zipf(keys, s);
        Random rnd = new Random(seed);
        long[] t = new long[length];
        long fresh = 2_000_000_000L;
        for (int i = 0; i < length; i++) t[i] = rnd.nextDouble() < fracUnicas ? fresh++ : z.next(rnd);
        return t;
    }

    /**
     * Rajadas: metade dos acessos é Zipf; a outra metade é de chaves novas que aparecem e são acessadas
     * algumas vezes em seguida (entre as 50 mais recentes) e depois somem. Premia recência.
     */
    static long[] rajadas(int keys, double s, int length, long seed) {
        java.util.Random rnd = new java.util.Random(seed);
        Zipf z = new Zipf(keys, s);
        long[] t = new long[length];
        long next = 3_000_000_000L;
        for (int i = 0; i < length; i++) {
            if (rnd.nextBoolean()) {
                t[i] = z.next(rnd);
            } else if (rnd.nextInt(4) == 0) {
                t[i] = next++;
            } else {
                t[i] = next - 1 - rnd.nextInt((int) Math.min(50, Math.max(1, next - 3_000_000_000L)));
            }
        }
        return t;
    }

    /**
     * Zipf com um scan misturado: a partir de {@code at}, um acesso sim, um não é uma chave fria nova
     * (como um job de relatório rodando junto com o tráfego normal), até esgotar {@code scanLength} chaves.
     */
    static long[] scanMisturado(int keys, double s, int length, int at, int scanLength, long seed) {
        long[] base = zipf(keys, s, length, seed);
        long[] t = new long[length + scanLength];
        int b = 0, sc = 0;
        for (int i = 0; i < t.length; i++) {
            boolean scanTurn = i >= at && sc < scanLength && ((i - at) & 1) == 1;
            t[i] = scanTurn ? 1_000_000_000L + sc++ : base[b++];
        }
        return t;
    }

    static boolean isScan(long k) {
        return k >= 1_000_000_000L && k < 2_000_000_000L;
    }
}
