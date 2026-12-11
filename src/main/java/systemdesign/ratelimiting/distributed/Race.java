package systemdesign.ratelimiting.distributed;

import java.util.PriorityQueue;
import java.util.Random;

/**
 * A corrida no contador central. Cada comando chega ao Redis meia ida e volta depois de sair do
 * gateway; o Redis executa um comando por vez, na ordem de chegada. Três formas de checar o limite.
 */
final class Race {

    private Race() {
    }

    record Outcome(int atomic, int getIncr, int getSet, int finalCounter) {
    }

    private record Ev(double at, long seq, Runnable op) {
    }

    static Outcome run(int ratePerSec, int count, double rttMedianMs, long seed) {
        int limit = DistributedRateLimitDemo.L;
        double[] t = new double[count];
        Random r = new Random(seed);
        double x = 0;
        for (int i = 0; i < count; i++) {
            x += -Math.log(1 - r.nextDouble()) * 1000.0 / ratePerSec;
            t[i] = x;
        }
        double[] rtt1 = new double[count], rtt2 = new double[count];
        for (int i = 0; i < count; i++) {
            rtt1[i] = rttMedianMs * Math.exp(0.5 * r.nextGaussian());
            rtt2[i] = rttMedianMs * Math.exp(0.5 * r.nextGaussian());
        }

        // INCR atômico: o Redis incrementa e devolve; admite se o resultado <= L.
        int[] counter = {0};
        int[] admitted = {0};
        PriorityQueue<Ev> q = queue();
        long[] seq = {0};
        for (int i = 0; i < count; i++) {
            q.add(new Ev(t[i] + rtt1[i] / 2, seq[0]++, () -> {
                if (++counter[0] <= limit) admitted[0]++;
            }));
        }
        drain(q);
        int atomic = admitted[0];

        // GET, compara, INCR: o contador fica certo, mas várias leem o mesmo valor antes dos INCR.
        counter[0] = 0;
        admitted[0] = 0;
        for (int i = 0; i < count; i++) {
            final int k = i;
            q.add(new Ev(t[i] + rtt1[i] / 2, seq[0]++, () -> {
                if (counter[0] < limit) {
                    admitted[0]++;
                    q.add(new Ev(t[k] + rtt1[k] + rtt2[k] / 2, seq[0]++, () -> counter[0]++));
                }
            }));
        }
        drain(q);
        int getIncr = admitted[0];

        // GET, compara, SET count+1: além disso, perde atualizações (duas escrevem o mesmo valor).
        counter[0] = 0;
        admitted[0] = 0;
        for (int i = 0; i < count; i++) {
            final int k = i;
            q.add(new Ev(t[i] + rtt1[i] / 2, seq[0]++, () -> {
                int seen = counter[0];
                if (seen < limit) {
                    admitted[0]++;
                    q.add(new Ev(t[k] + rtt1[k] + rtt2[k] / 2, seq[0]++, () -> counter[0] = seen + 1));
                }
            }));
        }
        drain(q);
        return new Outcome(atomic, getIncr, admitted[0], counter[0]);
    }

    private static PriorityQueue<Ev> queue() {
        return new PriorityQueue<>((a, b) -> a.at != b.at ? Double.compare(a.at, b.at) : Long.compare(a.seq, b.seq));
    }

    private static void drain(PriorityQueue<Ev> q) {
        while (!q.isEmpty()) q.poll().op().run();
    }
}
