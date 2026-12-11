package systemdesign.casestudies.adclicks;

import java.util.List;

/**
 * Log particionado por ad_id (exemplo 22): cada partição tem um consumidor que agrega {@code capacity} cliques por segundo.
 * O anúncio viral cai inteiro numa partição só e ela atrasa. Com sal, o viral vira {@code salt} chaves
 * ("ad-viral#0".."ad-viral#15") espalhadas pelas partições; uma segunda etapa soma as parciais de cada janela.
 */
final class HotPartition {

    record Result(int hottest, long maxLagEvents, double maxLagSeconds, int drainedAtSecond, long secondStageMsgs, double othersMaxLagSeconds) {
    }

    private HotPartition() {
    }

    static int partitionOf(String key, int partitions) {
        int h = key.hashCode() * 0x9E3779B1;
        return Math.floorMod(h ^ (h >>> 16), partitions);
    }

    static Result run(List<Click> clicks, int partitions, int capacity, int salt) {
        int seconds = (int) (clicks.get(clicks.size() - 1).arriveMs() / 1000) + 2;
        long[][] arrivals = new long[partitions][seconds];
        for (Click c : clicks) {
            String key = c.adKey();
            if (c.ad() == 0 && salt > 1) key = key + "#" + (c.id() % salt);
            arrivals[partitionOf(key, partitions)][(int) (c.arriveMs() / 1000)]++;
        }
        long[] maxLag = new long[partitions];
        int[] drained = new int[partitions];
        for (int p = 0; p < partitions; p++) {
            long backlog = 0;
            for (int s = 0; s < seconds; s++) {
                backlog += arrivals[p][s];
                backlog -= Math.min(backlog, capacity);
                if (backlog > maxLag[p]) maxLag[p] = backlog;
                if (backlog > 0) drained[p] = s + 1;
            }
        }
        int hottest = 0;
        for (int p = 1; p < partitions; p++) if (maxLag[p] > maxLag[hottest]) hottest = p;
        long others = 0;
        for (int p = 0; p < partitions; p++) if (p != hottest) others = Math.max(others, maxLag[p]);
        long windows = Workload.SECONDS / 60;
        long secondStage = salt > 1 ? windows * salt : 0;
        return new Result(hottest, maxLag[hottest], (double) maxLag[hottest] / capacity, drained[hottest], secondStage, (double) others / capacity);
    }
}
