package systemdesign.resilience.autoscaling;

import java.util.Random;

/**
 * Demanda em requisições por segundo, minuto a minuto, por 2 dias (2.880 minutos).
 *
 *  - Ciclo diário: mínimo às 04:00 (300 req/s), máximo às 16:00 (1.200 req/s).
 *  - Crescimento lento: +10% ao longo dos 2 dias.
 *  - Ruído de ±5% por minuto.
 *  - Evento (opcional): no dia 2, às 13:00, a demanda vai a {@code spikeFactor}× por 30 minutos,
 *    de um minuto para o outro (uma notícia, um push). Não aconteceu no dia 1, então quem prevê pelo
 *    dia anterior não o vê chegando.
 */
final class Load {

    static final int MINUTES = 2 * 1440;
    static final int SPIKE_START = 1440 + 13 * 60, SPIKE_LEN = 30;

    private Load() {
    }

    static double[] generate(long seed, double spikeFactor) {
        return generate(seed, spikeFactor, 1);
    }

    /** {@code rush}: todo dia às 09:00 a demanda sobe {@code rush}× em 5 minutos e fica assim por 1 hora (previsível). */
    static double[] generate(long seed, double spikeFactor, double rush) {
        Random rnd = new Random(seed);
        double[] d = new double[MINUTES];
        for (int m = 0; m < MINUTES; m++) {
            int t = m % 1440;
            double shape = 0.5 - 0.5 * Math.cos(2 * Math.PI * (t - 4 * 60) / 1440.0);
            double base = 300 + 900 * shape;
            double growth = 1 + 0.10 * m / MINUTES;
            double noise = 1 + 0.05 * (2 * rnd.nextDouble() - 1);
            d[m] = base * growth * noise;
            if (rush > 1 && t >= 9 * 60 && t < 10 * 60) d[m] *= 1 + (rush - 1) * Math.min(1, (t - 9 * 60 + 1) / 5.0);
            if (spikeFactor > 1 && m >= SPIKE_START && m < SPIKE_START + SPIKE_LEN) d[m] *= spikeFactor;
        }
        return d;
    }

    static String clock(int m) {
        int t = m % 1440;
        return String.format("dia %d %02d:%02d", m / 1440 + 1, t / 60, t % 60);
    }
}
