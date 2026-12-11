package systemdesign.partitioning.multiregion;

import java.util.Random;

/**
 * Três regiões e a rede entre elas. Os RTTs são PREMISSAS (valores típicos de nuvem, não medidos):
 *
 *            SP      VA      FR
 *   SP        2     120     200      SP = São Paulo, VA = Virgínia, FR = Frankfurt
 *   VA      120       2      90
 *   FR      200      90       2
 *
 * Uma mensagem de replicação assíncrona leva meio RTT + até 50 ms de lote + um jitter exponencial
 * (média 10 ms). Uma ida e volta de cliente leva o RTT ± 10%.
 */
final class Regions {

    static final int SP = 0, VA = 1, FR = 2, N = 3;
    static final String[] NAME = {"SP", "VA", "FR"};
    static final double[][] RTT = {
            {2, 120, 200},
            {120, 2, 90},
            {200, 90, 2}};

    private Regions() {
    }

    /** Ida e volta entre regiões, com ±10% de variação. */
    static double rtt(int a, int b, Random rnd) {
        return RTT[a][b] * (0.9 + 0.2 * rnd.nextDouble());
    }

    /** Atraso de uma mensagem de replicação assíncrona de a para b. */
    static double replicationDelay(int a, int b, Random rnd) {
        if (a == b) return 0;
        return RTT[a][b] / 2 + 50 * rnd.nextDouble() - 10 * Math.log(1 - rnd.nextDouble());
    }

    /** Menor RTT de a para alguma outra região (o "vizinho mais próximo" de um quórum de 2 de 3). */
    static double nearestOther(int a) {
        double best = Double.MAX_VALUE;
        for (int b = 0; b < N; b++) if (b != a) best = Math.min(best, RTT[a][b]);
        return best;
    }
}
