package systemdesign.observability.slo;

import java.util.Random;

/**
 * 90 dias de deploys contra um SLO de 99,9% em 30 dias rolantes, medido em "minutos de queda equivalentes"
 * (minutos × fração de erro, com tráfego uniforme). O azar é sorteado uma vez por janela de deploy,
 * então as políticas comparadas enfrentam exatamente os mesmos deploys ruins.
 */
final class Policy {

    static final int DAYS = 90, DEPLOYS_PER_DAY = 3, WINDOW = 30;
    static final double BUDGET = Nines.budgetMinutes(0.999, WINDOW);
    static final double P_BAD = 0.05, BAD_RATE = 0.20, BAD_MIN = 30, CANARY_SHARE = 0.05;
    static final double BASE_PER_DAY = 1440 * Timeline.BASE;
    static final int INFRA_DAY = 40;
    static final double INFRA_MIN = 25;

    static final boolean[] BAD = new boolean[DAYS * DEPLOYS_PER_DAY];

    static {
        Random rnd = new Random(95);
        for (int i = 0; i < BAD.length; i++) BAD[i] = rnd.nextDouble() < P_BAD;
    }

    enum Kind { NONE, FREEZE, FREEZE_CANARY, CANARY_ALWAYS }

    record Result(Kind kind, int shipped, int badShipped, int violatedDays, double maxUsed, int frozenDays) {
    }

    static Result run(Kind k) {
        double[] spent = new double[DAYS];
        int shipped = 0, badShipped = 0, violated = 0, frozen = 0;
        double maxUsed = 0;
        for (int d = 0; d < DAYS; d++) {
            double used = window(spent, d - 1) / BUDGET;
            boolean freeze = (k == Kind.FREEZE || k == Kind.FREEZE_CANARY) && used >= 1.0;
            boolean canary = k == Kind.CANARY_ALWAYS || (k == Kind.FREEZE_CANARY && used >= 0.5);
            spent[d] = BASE_PER_DAY + (d == INFRA_DAY ? INFRA_MIN : 0);
            if (freeze) frozen++;
            for (int s = 0; s < DEPLOYS_PER_DAY; s++) {
                if (freeze) continue;
                shipped++;
                if (BAD[d * DEPLOYS_PER_DAY + s]) {
                    badShipped++;
                    spent[d] += BAD_RATE * BAD_MIN * (canary ? CANARY_SHARE : 1);
                }
            }
            double now = window(spent, d) / BUDGET;
            maxUsed = Math.max(maxUsed, now);
            if (now > 1.0) violated++;
        }
        return new Result(k, shipped, badShipped, violated, maxUsed, frozen);
    }

    static double window(double[] spent, int d) {
        double s = 0;
        for (int i = Math.max(0, d - WINDOW + 1); i <= d; i++) s += spent[i];
        return s;
    }

    static int badSlots() {
        int n = 0;
        for (boolean b : BAD) if (b) n++;
        return n;
    }
}
