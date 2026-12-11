package systemdesign.resilience.multitenancy;

import java.util.Random;

/**
 * Raio de impacto de um tenant "venenoso" (uma requisição que derruba o worker que a processa).
 *
 *  - Sharding simples: os N workers são divididos em N/k células de k workers; cada tenant mora numa
 *    célula. O venenoso derruba a célula inteira, e todos os vizinhos de célula ficam fora (1 em N/k).
 *  - Shuffle sharding: cada tenant recebe k workers sorteados entre os N. O venenoso derruba os k dele;
 *    um outro tenant só fica totalmente fora se os k dele forem exatamente esses: 1 em C(N, k).
 *    Quem compartilha só alguns workers fica degradado, mas continua servido pelos que sobraram.
 */
final class ShuffleSharding {

    record Impact(double fullyDown, double degraded, double theoryFullyDown) {
    }

    static Impact simple(int n, int k, int tenants, long seed) {
        Random rnd = new Random(seed);
        int cells = n / k, poisonCell = 0, down = 0;
        for (int t = 0; t < tenants; t++) if (rnd.nextInt(cells) == poisonCell) down++;
        return new Impact((double) down / tenants, 0, 1.0 / cells);
    }

    static Impact shuffle(int n, int k, int tenants, long seed) {
        Random rnd = new Random(seed);
        long poison = pick(rnd, n, k);
        int full = 0, partial = 0;
        for (int t = 0; t < tenants; t++) {
            long mine = pick(rnd, n, k);
            int shared = Long.bitCount(mine & poison);
            if (shared == k) full++;
            else if (shared > 0) partial++;
        }
        return new Impact((double) full / tenants, (double) partial / tenants, 1.0 / binom(n, k));
    }

    /** k workers distintos entre n (n <= 64), como máscara de bits. */
    static long pick(Random rnd, int n, int k) {
        long m = 0;
        while (Long.bitCount(m) < k) m |= 1L << rnd.nextInt(n);
        return m;
    }

    static double binom(int n, int k) {
        double r = 1;
        for (int i = 1; i <= k; i++) r = r * (n - k + i) / i;
        return r;
    }

    private ShuffleSharding() {
    }
}
