package systemdesign.casestudies.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Um servidor de conexão cai e {@code clients} celulares tentam reconectar ao mesmo tempo.
 *
 * Reconectar custa caro: handshake TLS, autenticação, registrar a sessão e sincronizar as conversas.
 * O resto do cluster aceita {@code capacityPerS} reconexões por segundo; o excesso é recusado e o
 * cliente tenta de novo conforme a sua política. Sem espalhar as tentativas, elas chegam em ondas
 * sincronizadas (efeito manada, o mesmo do exemplo 08).
 */
final class Reconnect {

    enum Policy { FIXED_1S, EXPONENTIAL, EXPONENTIAL_FULL_JITTER }

    record Result(Policy policy, long attempts, long rejected, double peakPerS, double p99s, double allS, int stillOut) {
    }

    private Reconnect() {
    }

    static Result run(int clients, int capacityPerS, Policy policy, long seed) {
        Random rnd = new Random(seed);
        double bucketMs = 100;
        int perBucket = (int) (capacityPerS * bucketMs / 1000);
        int buckets = 100_000;                                   // até 10.000 s
        List<List<int[]>> schedule = new ArrayList<>();          // por balde: {cliente, tentativa}
        for (int i = 0; i < buckets; i++) schedule.add(new ArrayList<>());
        for (int c = 0; c < clients; c++) {
            double first = policy == Policy.EXPONENTIAL_FULL_JITTER ? rnd.nextDouble() * 1000 : 50 + rnd.nextDouble() * 100;  // todos notam a queda quase juntos
            schedule.get((int) (first / bucketMs)).add(new int[]{c, 0});
        }
        long attempts = 0, rejected = 0;
        int gaveUp = 0;
        int peak = 0, connected = 0, p99Bucket = -1, allBucket = -1;
        for (int b = 0; b < buckets && connected < clients; b++) {
            List<int[]> now = schedule.get(b);
            attempts += now.size();
            peak = Math.max(peak, now.size());
            java.util.Collections.shuffle(now, rnd);
            for (int i = 0; i < now.size(); i++) {
                int[] a = now.get(i);
                if (i < perBucket) {
                    connected++;
                } else {
                    rejected++;
                    int n = a[1] + 1;
                    double wait = switch (policy) {
                        case FIXED_1S -> 1000;
                        case EXPONENTIAL -> Math.min(60_000, 1000 * Math.pow(2, n - 1));
                        case EXPONENTIAL_FULL_JITTER -> rnd.nextDouble() * Math.min(60_000, 1000 * Math.pow(2, n - 1));
                    };
                    int nb = b + Math.max(1, (int) Math.round(wait / bucketMs));
                    if (nb < buckets) schedule.get(nb).add(new int[]{a[0], n});
                    else gaveUp++;
                }
            }
            if (p99Bucket < 0 && connected >= clients * 0.99) p99Bucket = b;
            if (connected >= clients) allBucket = b;
            schedule.set(b, List.of());                          // libera a memória do balde já processado
        }
        return new Result(policy, attempts, rejected, peak * 1000 / bucketMs, p99Bucket < 0 ? -1 : (p99Bucket + 1) * bucketMs / 1000,
                allBucket < 0 ? -1 : (allBucket + 1) * bucketMs / 1000, clients - connected);
    }
}
