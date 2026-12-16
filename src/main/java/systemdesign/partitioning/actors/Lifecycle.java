package systemdesign.partitioning.actors;

import java.util.Arrays;

/**
 * Cenário 3: ativação sob demanda e desativação por ociosidade em escala.
 *
 * <p>20.000 atores com popularidade Zipf (s = 1), 200 pedidos/s por 2 h. Ator ativo: 2 ms (rede + turno).
 * Ator inativo: soma o registro no diretório (1 ms) e a carga do estado (5 ms + exponencial de média 5 ms).
 * Cada ativação ocupa 50 KB (premissa). Ociosidade exata: o ator sai da memória {@code idle} depois do último uso.
 */
final class Lifecycle {
    private Lifecycle() {
    }

    static final int ACTORS = 20_000;
    static final double RATE = 200;            // pedidos/s
    static final long HORIZON = 7_200_000_000L; // 2 h em µs
    static final long WARM = 2_000, DIR = 1_000, LOAD_MIN = 5_000;
    static final double LOAD_MEAN = 5_000;
    static final int KB_PER_ACTIVATION = 50;

    record Result(long idleUs, long requests, double coldPct, double avgResident, int peakResident, long loads,
                  long p50, long p99, long p999) {
        double avgMb() {
            return avgResident * KB_PER_ACTIVATION / 1024.0;
        }
    }

    static double[] zipfCdf(int n, double s) {
        double[] c = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += 1.0 / Math.pow(i + 1, s);
            c[i] = sum;
        }
        for (int i = 0; i < n; i++) c[i] /= sum;
        return c;
    }

    static int sample(double[] cdf, double u) {
        int i = Arrays.binarySearch(cdf, u);
        return i >= 0 ? i : Math.min(cdf.length - 1, -i - 1);
    }

    static Result run(long idleUs, long seed) {
        Rng rng = new Rng(seed);
        Rng loadRng = new Rng(seed * 31 + 7);   // separado: a carga é a mesma para todo idle
        double[] cdf = zipfCdf(ACTORS, 1.0);
        long[] last = new long[ACTORS];
        Arrays.fill(last, Long.MIN_VALUE);
        Stats lat = new Stats();
        long t = 0, cold = 0, n = 0, nextSample = 0;
        double residentSum = 0;
        int samples = 0, peak = 0;
        double clock = 0;
        while (true) {
            clock += rng.exp(1e6 / RATE);
            t = (long) clock;
            if (t >= HORIZON) break;
            // amostra a cada 10 s quantas ativações estão na memória
            while (nextSample <= t) {
                int res = 0;
                for (int i = 0; i < ACTORS; i++) if (last[i] != Long.MIN_VALUE && (idleUs == Long.MAX_VALUE || nextSample - last[i] < idleUs)) res++;
                residentSum += res;
                samples++;
                peak = Math.max(peak, res);
                nextSample += 10_000_000;
            }
            int a = sample(cdf, rng.nextDouble());
            boolean active = last[a] != Long.MIN_VALUE && (idleUs == Long.MAX_VALUE || t - last[a] < idleUs);
            long l = WARM;
            if (!active) {
                cold++;
                l += DIR + LOAD_MIN + (long) loadRng.exp(LOAD_MEAN);
            }
            lat.add(l);
            last[a] = t;
            n++;
        }
        return new Result(idleUs, n, 100.0 * cold / n, residentSum / samples, peak, cold, lat.pct(50), lat.pct(99), lat.pct(99.9));
    }
}
