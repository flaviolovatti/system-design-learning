package systemdesign.resilience.multitenancy;

import java.util.Random;

/**
 * Pool compartilhado × silo dedicado, e o tenant quente no banco.
 *
 * Pool × silo: cada tenant tem um dia de carga minuto a minuto, com o pico numa hora sorteada
 * (fusos e hábitos diferentes). Um silo precisa de capacidade para o PRÓPRIO pico; o pool, para o pico
 * da SOMA, que é bem menor que a soma dos picos porque os picos não coincidem (multiplexação estatística).
 *
 * Tenant quente: linhas distribuídas por hash(tenant_id) em shards. Com tamanhos de cauda longa, o
 * shard do maior tenant fica muito acima da média, por mais shards que se tenha.
 */
final class Capacity {

    record PoolVsSilo(double siloWorkers, double poolWorkers) {
    }

    static PoolVsSilo poolVsSilo(int tenants, long seed) {
        Random rnd = new Random(seed);
        int minutes = 24 * 60;
        double[] sum = new double[minutes];
        double sumOfPeaks = 0;
        for (int t = 0; t < tenants; t++) {
            double base = 50 + rnd.nextDouble() * 150;              // req/s médio do tenant
            double peakHour = rnd.nextDouble() * 24;
            double peak = 0;
            for (int m = 0; m < minutes; m++) {
                double h = m / 60.0, d = Math.min(Math.abs(h - peakHour), 24 - Math.abs(h - peakHour));
                double load = base * (0.4 + 2.6 * Math.exp(-d * d / 2)) * (0.9 + 0.2 * rnd.nextDouble());
                sum[m] += load;
                peak = Math.max(peak, load);
            }
            sumOfPeaks += peak;
        }
        double peakOfSum = 0;
        for (double v : sum) peakOfSum = Math.max(peakOfSum, v);
        double perWorker = 100 * 0.7;                                 // 100 req/s por worker, até 70% de uso
        return new PoolVsSilo(sumOfPeaks / perWorker, peakOfSum / perWorker);
    }

    record HotShard(double largestTenantShare, double maxOverAvg, double maxOverAvgSplit) {
    }

    /** {@code splitTop} tenants maiores espalhados por (tenant, usuário) em vez de só tenant. */
    static HotShard hotTenant(int tenants, int shards, int splitTop) {
        double h = 0;
        for (int i = 1; i <= tenants; i++) h += Math.pow(i, -1.1);
        double[] byShard = new double[shards], split = new double[shards];
        double top = 0;
        for (int t = 0; t < tenants; t++) {
            double share = Math.pow(t + 1, -1.1) / h;
            top = Math.max(top, share);
            int s = Math.floorMod(Long.hashCode(mix(t)), shards);
            byShard[s] += share;
            if (t < splitTop) for (int i = 0; i < shards; i++) split[i] += share / shards;
            else split[s] += share;
        }
        return new HotShard(top, max(byShard) * shards, max(split) * shards);
    }

    static long mix(long x) {
        x ^= x >>> 33; x *= 0xff51afd7ed558ccdL; x ^= x >>> 33; x *= 0xc4ceb9fe1a85ec53L; x ^= x >>> 33;
        return x;
    }

    static double max(double[] a) {
        double m = 0;
        for (double v : a) m = Math.max(m, v);
        return m;
    }

    private Capacity() {
    }
}
