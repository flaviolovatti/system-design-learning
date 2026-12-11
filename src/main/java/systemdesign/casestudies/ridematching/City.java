package systemdesign.casestudies.ridematching;

import java.util.Random;

/**
 * Uma cidade sintética de 20 km × 20 km, com um rio no meio (x = 10 km) e só três pontes.
 *
 * Premissas declaradas (não são medições):
 *  - velocidade média urbana de 30 km/h, ou 0,5 km por minuto;
 *  - o trajeto pela malha é em "L" (distância de Manhattan) e, se cruza o rio, passa pela ponte
 *    que der o menor caminho. Por isso o motorista mais próximo em linha reta pode estar do outro
 *    lado do rio e chegar bem depois de um que parece mais longe;
 *  - a demanda se concentra num centro quente (em torno de 7 km, 10 km) e em quatro bairros.
 */
final class City {

    static final double SIZE = 20, RIVER_X = 10;
    static final double[] BRIDGES_Y = {3, 10, 17};
    static final double KM_PER_MIN = 0.5;

    private static final double[][] HOTSPOTS = { // x, y, desvio (km), peso
            {7.0, 10.0, 1.2, 0.40}, {13.5, 6.0, 1.5, 0.15}, {14.0, 15.0, 1.5, 0.15}, {4.0, 4.0, 1.8, 0.10}, {4.0, 16.0, 1.8, 0.10}};

    private City() {
    }

    static double straight(double x1, double y1, double x2, double y2) {
        return Math.hypot(x1 - x2, y1 - y2);
    }

    /** Distância pela malha (km): Manhattan, com desvio pela ponte quando cruza o rio. */
    static double roadKm(double x1, double y1, double x2, double y2) {
        boolean cross = (x1 < RIVER_X) != (x2 < RIVER_X);
        if (!cross) return Math.abs(x1 - x2) + Math.abs(y1 - y2);
        double best = Double.MAX_VALUE;
        for (double by : BRIDGES_Y) {
            best = Math.min(best, Math.abs(x1 - x2) + Math.abs(y1 - by) + Math.abs(by - y2));
        }
        return best;
    }

    /** Tempo pela malha, em segundos. */
    static double roadSeconds(double x1, double y1, double x2, double y2) {
        return roadKm(x1, y1, x2, y2) / KM_PER_MIN * 60;
    }

    /** Um ponto sorteado pela densidade de demanda (20% espalhado pela cidade, 80% nos polos). */
    static double[] demandPoint(Random rnd) {
        if (rnd.nextDouble() < 0.20) return new double[]{rnd.nextDouble() * SIZE, rnd.nextDouble() * SIZE};
        double r = rnd.nextDouble() * 0.90, acc = 0;
        for (double[] h : HOTSPOTS) {
            acc += h[3];
            if (r <= acc) return clamp(h[0] + rnd.nextGaussian() * h[2], h[1] + rnd.nextGaussian() * h[2]);
        }
        double[] h = HOTSPOTS[0];
        return clamp(h[0] + rnd.nextGaussian() * h[2], h[1] + rnd.nextGaussian() * h[2]);
    }

    static double[] clamp(double x, double y) {
        return new double[]{Math.max(0.01, Math.min(SIZE - 0.01, x)), Math.max(0.01, Math.min(SIZE - 0.01, y))};
    }
}
