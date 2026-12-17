package systemdesign.resilience.chaos;

import java.util.SplittableRandom;

/**
 * Dois modelos de programa de caos: fallbacks que nunca rodaram e a frequência dos experimentos ao longo de um ano.
 */
final class Program {

    // ---------------- fallbacks ----------------

    record Dependency(String name, String fallback, String defect, double share) {}

    static final Dependency[] DEPS = {
        new Dependency("recomendações", "lista dos mais vendidos", null, 1.0),
        new Dependency("avaliações", "esconde o bloco", "template espera lista e recebe null", 1.0),
        new Dependency("frete estimado", "\"calcule no carrinho\"", null, 0.6),
        new Dependency("cupons", "página sem cupom", "fallback lê chave de config renomeada", 0.3),
        new Dependency("estoque em tempo real", "último estoque em cache", "cache do fallback está na mesma região que caiu", 1.0),
        new Dependency("busca de parecidos", "esconde o carrossel", null, 0.8),
    };

    /** Falhas reais por dia de cada dependência (premissa): uma a cada ~200 dias. */
    static final double REAL_FAILURE_PER_DAY = 1.0 / 200;

    /** Quantas falhas reais (que exercitariam o fallback) acontecem em {@code days} dias, por dependência. */
    static int[] realFailures(int days, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        int[] n = new int[DEPS.length];
        for (int d = 0; d < days; d++) for (int i = 0; i < DEPS.length; i++) if (r.nextDouble() < REAL_FAILURE_PER_DAY) n[i]++;
        return n;
    }

    // ---------------- frequência ----------------

    enum Strategy {
        NONE("sem caos"), GAMEDAY("game day trimestral"), WEEKLY("experimento semanal automatizado"),
        CI_WEEKLY("caos no CI + semanal em produção");
        final String label;
        Strategy(String l) { label = l; }
    }

    /** Premissas: defeitos latentes entram com 3% dos dias de deploy; um evento real expõe cada defeito vivo com 1/45 por dia. */
    static final double DEFECT_PER_DAY = 0.03, TRIGGER_PER_DAY = 1.0 / 45;
    static final double P_GAMEDAY = 0.8, P_WEEKLY = 0.6, P_CI = 0.5;
    static final int[] GAMEDAYS = {45, 136, 227, 318};

    record Year(double incidents, double defectDays, double found, double introduced) {}

    static Year simulate(Strategy s, int years, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        long inc = 0, dd = 0, found = 0, intro = 0;
        for (int y = 0; y < years; y++) {
            int[] alive = new int[64];
            int n = 0;
            for (int d = 0; d < 365; d++) {
                // 1) deploy do dia pode introduzir um defeito
                boolean newDefect = r.nextDouble() < DEFECT_PER_DAY;
                double ciDraw = r.nextDouble();
                if (newDefect) {
                    intro++;
                    if (s == Strategy.CI_WEEKLY && ciDraw < P_CI) found++;
                    else alive[n++] = d;
                }
                // 2) experimento do dia
                boolean gd = false;
                for (int g : GAMEDAYS) if (g == d) gd = true;
                double pFind = switch (s) {
                    case GAMEDAY -> gd ? P_GAMEDAY : 0;
                    case WEEKLY, CI_WEEKLY -> d % 7 == 3 ? P_WEEKLY : 0;
                    default -> 0;
                };
                // 3) cada defeito vivo: achado pelo experimento ou exposto por um evento real
                int m = 0;
                for (int i = 0; i < n; i++) {
                    double uf = r.nextDouble(), ut = r.nextDouble();
                    if (uf < pFind) { found++; continue; }
                    if (ut < TRIGGER_PER_DAY) { inc++; continue; }
                    alive[m++] = alive[i];
                }
                n = m;
                dd += n;
            }
        }
        return new Year((double) inc / years, (double) dd / years, (double) found / years, (double) intro / years);
    }
}
