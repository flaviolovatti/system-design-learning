package systemdesign.casestudies.ridematching;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Oferecer a corrida ao motorista e reservar o motorista sem que dois pedidos o peguem.
 *
 * Comportamento do motorista (premissa declarada): aceita 70% das ofertas em 2 a 8 s, recusa 20% em
 * 2 a 5 s e ignora 10% (a oferta expira no timeout).
 */
final class Offers {

    private Offers() {
    }

    record OfferResult(double meanSec, double p90Sec, double p99Sec, double offersPerMatch, double wastedAccepts) {
    }

    /** Oferta para {@code parallel} motoristas por vez; o primeiro que aceitar leva. */
    static OfferResult offers(int requests, double timeoutSec, int parallel, long seed) {
        Random rnd = new Random(seed);
        List<Double> times = new ArrayList<>();
        long offers = 0, wasted = 0;
        for (int q = 0; q < requests; q++) {
            double t = 0;
            while (true) {
                double firstAccept = Double.MAX_VALUE, roundEnd = 0;
                int accepts = 0;
                for (int p = 0; p < parallel; p++) {
                    offers++;
                    double u = rnd.nextDouble();
                    if (u < 0.70) {
                        double at = 2 + rnd.nextDouble() * 6;
                        accepts++;
                        firstAccept = Math.min(firstAccept, at);
                    } else if (u < 0.90) {
                        roundEnd = Math.max(roundEnd, 2 + rnd.nextDouble() * 3);
                    } else {
                        roundEnd = Math.max(roundEnd, timeoutSec);
                    }
                }
                if (accepts > 0) {
                    wasted += accepts - 1;            // aceitaram e ouviram "a corrida já foi"
                    times.add(t + firstAccept);
                    break;
                }
                t += roundEnd;                        // todos recusaram ou ignoraram: próxima rodada
            }
        }
        double[] a = times.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double mean = times.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        return new OfferResult(mean, a[(int) (a.length * 0.9) - 1], a[(int) (a.length * 0.99) - 1],
                (double) offers / requests, (double) wasted / requests);
    }

    record RaceResult(int doubleBooked, int retries, int assigned) {
    }

    /**
     * Dois despachantes (por exemplo, os servidores de duas regiões vizinhas) atendem pedidos que chegam quase juntos
     * perto da fronteira. Cada um lê os motoristas livres, escolhe o mais próximo e grava a atribuição uma ida ao
     * banco depois. Sem reserva atômica, os dois podem gravar o mesmo motorista.
     */
    static RaceResult race(int pairs, boolean atomic, long seed) {
        Random rnd = new Random(seed);
        int doubleBooked = 0, retries = 0, assigned = 0;
        for (int p = 0; p < pairs; p++) {
            // 3 motoristas livres perto; distâncias sorteadas para cada pedido
            double[][] dist = new double[2][3];
            for (int q = 0; q < 2; q++) for (int d = 0; d < 3; d++) dist[q][d] = rnd.nextDouble();
            int[] owner = {-1, -1, -1};             // estado do motorista no banco: -1 livre, senão o pedido
            boolean concurrent = rnd.nextDouble() < 0.5;   // os dois leram antes de qualquer um gravar
            int[] choice = new int[2];
            for (int q = 0; q < 2; q++) choice[q] = argmin(dist[q], new boolean[3]);
            if (!concurrent) {
                // o segundo lê depois que o primeiro gravou: vê o motorista ocupado
                owner[choice[0]] = 0;
                boolean[] taken = {false, false, false};
                taken[choice[0]] = true;
                choice[1] = argmin(dist[1], taken);
                owner[choice[1]] = 1;
                assigned += 2;
                continue;
            }
            for (int q = 0; q < 2; q++) {
                int d = choice[q];
                if (!atomic) {
                    if (owner[d] != -1) doubleBooked++;  // sobrescreve: dois pedidos com o mesmo motorista
                    owner[d] = q;
                    assigned++;
                } else {
                    // UPDATE motorista SET pedido = ? WHERE id = ? AND pedido IS NULL  (compareAndSet)
                    boolean[] taken = {owner[0] != -1, owner[1] != -1, owner[2] != -1};
                    while (owner[d] != -1) {
                        retries++;
                        taken[d] = true;
                        d = argmin(dist[q], taken);
                    }
                    owner[d] = q;
                    assigned++;
                }
            }
        }
        return new RaceResult(doubleBooked, retries, assigned);
    }

    private static int argmin(double[] v, boolean[] skip) {
        int best = -1;
        for (int i = 0; i < v.length; i++) if (!skip[i] && (best < 0 || v[i] < v[best])) best = i;
        return best;
    }
}
