package systemdesign.partitioning.actors;

/**
 * Cenário 8: um silo novo entra num cluster de 4 silos com 10.000 ativações cada.
 *
 * <p>As ativações não migram sozinhas: cada minuto, 1/15 delas sai por ociosidade em cada silo e o mesmo
 * número de ativações novas é criado, colocado pela estratégia escolhida. "Forçado" desativa já no minuto 0
 * o excesso dos silos antigos, que é reativado (frio) no silo novo.
 */
final class Rebalance {
    private Rebalance() {
    }

    enum Mode { RANDOM, LEAST_OF_TWO, FORCED }

    static final int OLD = 4, PER_SILO = 10_000, MINUTES = 60;

    record Result(Mode mode, double[] ratioAt, int minutesTo110, int forcedCold) {
    }

    static final int[] MARKS = {1, 5, 15, 30, 60};

    static Result run(Mode mode, long seed) {
        Rng rng = new Rng(seed);
        int silos = OLD + 1;
        long[] cnt = new long[silos];
        for (int s = 0; s < OLD; s++) cnt[s] = PER_SILO;
        double[] carry = new double[silos];
        int forced = 0;
        if (mode == Mode.FORCED) {
            long target = (long) OLD * PER_SILO / silos;
            for (int s = 0; s < OLD; s++) {
                long excess = cnt[s] - target;
                cnt[s] -= excess;
                cnt[OLD] += excess;
                forced += (int) excess;
            }
        }
        double[] at = new double[MARKS.length];
        int to110 = ratio(cnt) <= 1.10 ? 0 : -1;
        for (int m = 1; m <= MINUTES; m++) {
            long gone = 0;
            for (int s = 0; s < silos; s++) {
                double x = cnt[s] / 15.0 + carry[s];
                long k = (long) x;
                carry[s] = x - k;
                cnt[s] -= k;
                gone += k;
            }
            for (long i = 0; i < gone; i++) {
                int s;
                if (mode == Mode.RANDOM) {
                    s = rng.nextInt(silos);
                } else {
                    int a = rng.nextInt(silos), b = rng.nextInt(silos);
                    s = cnt[b] < cnt[a] ? b : a;
                }
                cnt[s]++;
            }
            double r = ratio(cnt);
            if (to110 < 0 && r <= 1.10) to110 = m;
            for (int i = 0; i < MARKS.length; i++) if (MARKS[i] == m) at[i] = r;
        }
        return new Result(mode, at, to110, forced);
    }

    static double ratio(long[] c) {
        long max = 0, sum = 0;
        for (long x : c) {
            max = Math.max(max, x);
            sum += x;
        }
        return max / (sum / (double) c.length);
    }

    record Moved(int ids, int rendezvous, int modulo) {
    }

    /** Entradas de diretório que mudam de dono de 4 para 5 silos. */
    static Moved directoryMoves() {
        int n = OLD * PER_SILO, hrw = 0, mod = 0;
        for (int id = 0; id < n; id++) {
            if (Placement.directoryOwner(id, OLD) != Placement.directoryOwner(id, OLD + 1)) hrw++;
            if (Placement.hashSilo(id, OLD) != Placement.hashSilo(id, OLD + 1)) mod++;
        }
        return new Moved(n, hrw, mod);
    }
}
