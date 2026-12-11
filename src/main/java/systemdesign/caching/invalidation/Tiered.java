package systemdesign.caching.invalidation;

/**
 * Cache em dois níveis: cada servidor da frota tem um L1 em memória na frente do L2 compartilhado.
 *
 * <p>Para isolar o problema do L1, o L2 aqui é sempre correto (devolve a versão atual do banco). Uma escrita
 * pode avisar os L1 por pub/sub (com perda de mensagem configurável); sem aviso, só o TTL do L1 limpa.
 */
final class Tiered {

    static final class Params {
        int servers = 10;
        int keys = 200;
        double readsPerSec = 4000;
        double writesPerSec = 50;
        double l1TtlMs = 30_000;
        boolean pubsub;
        double lossProb;
        double pubsubDelayMeanMs = 5;
        double durationMs = 120_000;
        long seed = 77;
    }

    record Result(long reads, long l1Hits, long staleReads, double maxStaleMs, long messages) {
        double l1HitRate() {
            return (double) l1Hits / reads;
        }
    }

    static Result run(Params p) {
        Sim sim = new Sim(p.seed);
        int[] db = new int[p.keys];
        double[][] commitAt = new double[p.keys][];
        int[] nCommits = new int[p.keys];
        for (int k = 0; k < p.keys; k++) {
            commitAt[k] = new double[16];
            commitAt[k][0] = 0;
            nCommits[k] = 1;
        }
        int[][] l1Ver = new int[p.servers][p.keys];
        double[][] l1Exp = new double[p.servers][p.keys];
        for (int[] row : l1Ver) java.util.Arrays.fill(row, -1);
        double[] cdf = new double[p.keys];
        double sum = 0;
        for (int i = 0; i < p.keys; i++) {
            sum += 1.0 / (i + 1);
            cdf[i] = sum;
        }
        for (int i = 0; i < p.keys; i++) cdf[i] /= sum;
        long[] c = new long[4]; // reads, l1Hits, staleReads, messages
        double[] maxStale = {0};

        java.util.function.IntSupplier key = () -> {
            double u = sim.rnd.nextDouble();
            int lo = 0, hi = p.keys - 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (cdf[mid] < u) lo = mid + 1;
                else hi = mid;
            }
            return lo;
        };

        Runnable[] read = new Runnable[1];
        read[0] = () -> {
            int s = sim.rnd.nextInt(p.servers);
            int k = key.getAsInt();
            c[0]++;
            int v;
            if (l1Ver[s][k] >= 0 && l1Exp[s][k] > sim.now) {
                c[1]++;
                v = l1Ver[s][k];
            } else {
                v = db[k];
                l1Ver[s][k] = v;
                l1Exp[s][k] = sim.now + p.l1TtlMs;
            }
            if (v < db[k]) {
                double age = sim.now - commitAt[k][v + 1];
                if (age > CacheModel.STALE_MS) {
                    c[2]++;
                    maxStale[0] = Math.max(maxStale[0], age);
                }
            }
            if (sim.now < p.durationMs) sim.after(sim.exp(1000 / p.readsPerSec), read[0]);
        };
        Runnable[] write = new Runnable[1];
        write[0] = () -> {
            int k = key.getAsInt();
            db[k]++;
            if (nCommits[k] == commitAt[k].length) commitAt[k] = java.util.Arrays.copyOf(commitAt[k], nCommits[k] * 2);
            commitAt[k][nCommits[k]++] = sim.now;
            if (p.pubsub) {
                for (int s = 0; s < p.servers; s++) {
                    if (sim.rnd.nextDouble() < p.lossProb) continue;
                    int srv = s;
                    c[3]++;
                    sim.after(sim.exp(p.pubsubDelayMeanMs), () -> l1Ver[srv][k] = -1);
                }
            }
            if (sim.now < p.durationMs) sim.after(sim.exp(1000 / p.writesPerSec), write[0]);
        };
        sim.after(0, read[0]);
        sim.after(0, write[0]);
        sim.run(p.durationMs);
        return new Result(c[0], c[1], c[2], maxStale[0], c[3]);
    }
}
