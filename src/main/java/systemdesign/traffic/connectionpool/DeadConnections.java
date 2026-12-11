package systemdesign.traffic.connectionpool;

import java.util.Arrays;
import java.util.Random;

/**
 * Conexões que morrem paradas no pool.
 *
 * Premissas: um NAT/firewall no caminho descarta em silêncio conexões ociosas há mais de {@code natIdleMs}
 * (o NAT Gateway da AWS usa 350 s). Quem usa uma conexão morta só descobre depois das retransmissões TCP:
 * aqui, {@code deadHangMs} = 15 s (premissa). Então reconecta ({@code reconnectMs}) e tenta de novo.
 * Tráfego em rajadas: {@code burstReqs} requisições em {@code burstMs}, a cada {@code periodMs}.
 */
final class DeadConnections {

    enum Policy { NOTHING, KEEPALIVE, MAX_IDLE }

    record Result(int requests, int hung, double p50, double p99, double max, int reconnects) { }

    static Result run(Policy policy, long seed) {
        int pool = 10, bursts = 12, burstReqs = 1_000;
        double burstMs = 10_000, periodMs = 600_000, natIdleMs = 350_000, deadHangMs = 15_000;
        double queryMs = 2.5, reconnectMs = 6.5, keepaliveMs = 60_000, maxIdleMs = 300_000;
        Random rnd = new Random(seed);
        double[] freeAt = new double[pool], lastUse = new double[pool];
        boolean[] open = new boolean[pool];
        Arrays.fill(open, true);
        double[] lat = new double[bursts * burstReqs];
        int n = 0, hung = 0, reconnects = 0;
        for (int b = 0; b < bursts; b++) {
            double start = b * periodMs;
            double[] arrivals = new double[burstReqs];
            for (int i = 0; i < burstReqs; i++) arrivals[i] = start + rnd.nextDouble() * burstMs;
            Arrays.sort(arrivals);
            for (double t : arrivals) {
                int c = 0;
                for (int k = 1; k < pool; k++) if (freeAt[k] < freeAt[c]) c = k;
                double begin = Math.max(t, freeAt[c]);
                double cost = 0;
                double idle = begin - lastUse[c];
                if (policy == Policy.MAX_IDLE && open[c] && idle > maxIdleMs) open[c] = false;   // o pool fecha antes do NAT
                boolean dead = open[c] && policy != Policy.KEEPALIVE && idle > natIdleMs;
                if (dead) { cost += deadHangMs + reconnectMs; hung++; reconnects++; }
                else if (!open[c]) { cost += reconnectMs; reconnects++; }
                open[c] = true;
                cost += queryMs;
                freeAt[c] = begin + cost;
                lastUse[c] = freeAt[c];
                lat[n++] = freeAt[c] - t;
            }
        }
        Arrays.sort(lat);
        return new Result(n, hung, lat[n / 2], lat[(int) (n * 0.99)], lat[n - 1], reconnects);
    }
}
