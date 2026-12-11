package systemdesign.resilience.multitenancy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Carga de 40 tenants com tamanhos de cauda longa (Zipf, s = 1): o maior manda ~23% do tráfego e a
 * metade menor, juntos, menos de 10%. Chegadas de Poisson; tempo de serviço exponencial de média 10 ms.
 *
 * Premissas (declaradas na página): 16 workers × 100 req/s = 1.600 req/s de capacidade; a carga
 * normal é 60% disso. O "barulhento" é um tenant médio (o 6º maior) que, durante 10 s, manda 1.500 req/s.
 */
final class Workload {

    static final int TENANTS = 40, WORKERS = 16;
    static final double SERVICE_MS = 10, BASE_LOAD = 0.60 * WORKERS * 1000 / SERVICE_MS;   // 960 req/s
    static final int NOISY = 5;
    static final double DURATION_MS = 30_000, SPIKE_FROM = 10_000, SPIKE_TO = 20_000, SPIKE_RATE = 1_500;

    static double share(int t) {
        double h = 0;
        for (int i = 1; i <= TENANTS; i++) h += 1.0 / i;
        return (1.0 / (t + 1)) / h;
    }

    static double baseRate(int t) {
        return BASE_LOAD * share(t);
    }

    /** Gera as requisições; {@code spike} liga o pico do barulhento. */
    static List<SharedService.Req> generate(boolean spike, long seed) {
        Random rnd = new Random(seed);
        List<SharedService.Req> out = new ArrayList<>();
        for (int t = 0; t < TENANTS; t++) {
            poisson(out, rnd, t, baseRate(t), 0, DURATION_MS);
            if (spike && t == NOISY) poisson(out, rnd, t, SPIKE_RATE, SPIKE_FROM, SPIKE_TO);
        }
        out.sort(Comparator.comparingDouble(SharedService.Req::arrival));
        return out;
    }

    static void poisson(List<SharedService.Req> out, Random rnd, int tenant, double ratePerSec, double from, double to) {
        double t = from;
        while (true) {
            t += -Math.log(1 - rnd.nextDouble()) * 1000 / ratePerSec;
            if (t >= to) return;
            out.add(new SharedService.Req(tenant, t, -Math.log(1 - rnd.nextDouble()) * SERVICE_MS));
        }
    }

    private Workload() {
    }
}
