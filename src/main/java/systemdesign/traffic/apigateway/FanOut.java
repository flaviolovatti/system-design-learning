package systemdesign.traffic.apigateway;

import java.util.Arrays;

/**
 * Agregação no gateway: a página de produto chama 5 serviços.
 *
 * Premissas (latência de cada serviço = mediana × e^(0,35·N(0,1)), com uma cauda lenta rara):
 * <pre>
 *   catálogo       18 ms, 1% × 8   essencial
 *   estoque        12 ms, 1% × 8   essencial, depende do catálogo (precisa do SKU)
 *   preço          10 ms, 0,5% × 8 essencial
 *   avaliações     35 ms, 3% × 10  opcional
 *   recomendações  55 ms, 5% × 12  opcional
 * </pre>
 * mais 2 ms do próprio gateway por página. O gerador (mulberry32 + Box-Muller) é o mesmo da página HTML.
 */
public final class FanOut {

    public enum Strategy { SEQUENTIAL, PARALLEL_ALL, BUDGET }

    static final double[] MEDIAN = {18, 12, 10, 35, 55};
    static final double[] TAIL_P = {0.01, 0.01, 0.005, 0.03, 0.05};
    static final double[] TAIL_X = {8, 8, 8, 10, 12};
    static final double GATEWAY_MS = 2;

    public record Result(double[] lat, int complete, int degraded, int failed, int n) {
        public double p(double q) { return lat[Math.min(lat.length - 1, (int) Math.ceil(q * lat.length) - 1)]; }
        public double pct(int x) { return 100.0 * x / n; }
    }

    /** Gerador mulberry32: o mesmo algoritmo em Java e no JavaScript da página. */
    static final class Mulberry32 {
        private int a;
        Mulberry32(int seed) { a = seed; }
        double next() {
            a += 0x6D2B79F5;
            int t = a;
            t = (t ^ (t >>> 15)) * (t | 1);
            t ^= t + (t ^ (t >>> 7)) * (t | 61);
            return ((t ^ (t >>> 14)) & 0xFFFFFFFFL) / 4294967296.0;
        }
        double gauss() {
            double u1 = 1 - next(), u2 = next();
            return Math.sqrt(-2 * Math.log(u1)) * Math.cos(2 * Math.PI * u2);
        }
    }

    public static Result run(Strategy s, double budgetMs, int pages, int seed) {
        Mulberry32 rnd = new Mulberry32(seed);
        double[] lat = new double[pages];
        int complete = 0, degraded = 0, failed = 0;
        double[] d = new double[5];
        for (int i = 0; i < pages; i++) {
            for (int k = 0; k < 5; k++) {
                double v = MEDIAN[k] * Math.exp(0.35 * rnd.gauss());
                if (rnd.next() < TAIL_P[k]) v *= TAIL_X[k];
                d[k] = v;
            }
            double essential = Math.max(d[0] + d[1], d[2]);
            double optional = Math.max(d[3], d[4]);
            double t;
            switch (s) {
                case SEQUENTIAL -> { t = d[0] + d[1] + d[2] + d[3] + d[4]; complete++; }
                case PARALLEL_ALL -> { t = Math.max(essential, optional); complete++; }
                default -> {
                    if (essential > budgetMs) { t = budgetMs; failed++; }            // essencial estourou: erro
                    else if (optional > budgetMs) { t = budgetMs; degraded++; }      // corta o opcional atrasado
                    else { t = Math.max(essential, optional); complete++; }
                }
            }
            lat[i] = t + GATEWAY_MS;
        }
        Arrays.sort(lat);
        return new Result(lat, complete, degraded, failed, pages);
    }
}
