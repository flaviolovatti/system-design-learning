package systemdesign.casestudies.crawler;

import java.util.Random;

/**
 * Quanto revisitar cada página com um orçamento fixo de buscas por dia.
 *
 * Cada página muda como um processo de Poisson com taxa λ (mudanças por dia). Visitada a cada I dias, a
 * cópia guardada fica atualizada, em média, uma fração F = (1 − e^(−λI)) / (λI) do tempo (Cho e
 * Garcia-Molina, 2003).
 *
 * Três políticas para dividir B visitas por dia entre N páginas:
 *  - uniforme: todas com B/N visitas por dia;
 *  - proporcional: visitas ∝ λ (quem muda mais é visitado mais);
 *  - ótima: o máximo de ΣF com Σf = B, achado numericamente (multiplicador de Lagrange). Ela visita
 *    pouco ou nunca as páginas que mudam rápido demais para valer o esforço.
 */
final class Recrawl {

    record Result(double uniform, double proportional, double optimal, int neverVisited, double simulatedUniform) {
    }

    private Recrawl() {
    }

    static double freshness(double lambda, double visitsPerDay) {
        if (visitsPerDay <= 0) return 0;
        double x = lambda / visitsPerDay;
        return x < 1e-9 ? 1 : (1 - Math.exp(-x)) / x;
    }

    /** λ log-uniforme entre 1 mudança por ano e 1 por hora. */
    static double[] rates(int n, long seed) {
        Random r = new Random(seed);
        double[] l = new double[n];
        double lo = Math.log(1 / 365.0), hi = Math.log(24);
        for (int i = 0; i < n; i++) l[i] = Math.exp(lo + (hi - lo) * r.nextDouble());
        return l;
    }

    static Result compare(double[] lambda, double budgetPerDay) {
        int n = lambda.length;
        double sumL = 0;
        for (double l : lambda) sumL += l;
        double uni = 0, prop = 0;
        for (double l : lambda) {
            uni += freshness(l, budgetPerDay / n);
            prop += freshness(l, budgetPerDay * l / sumL);
        }
        double[] f = optimal(lambda, budgetPerDay);
        double opt = 0;
        int never = 0;
        for (int i = 0; i < n; i++) {
            opt += freshness(lambda[i], f[i]);
            if (f[i] == 0) never++;
        }
        return new Result(uni / n, prop / n, opt / n, never, simulateUniform(lambda, budgetPerDay / n, 60, 3));
    }

    /** dF/df = (1/λ)·(1 − e^(−x)(1 + x)), x = λ/f. Para cada μ, f_i resolve dF/df = μ (ou 0, se nem a 1ª visita vale μ). */
    static double[] optimal(double[] lambda, double budget) {
        double lo = 1e-12, hi = 1e6;                       // busca binária em escala log sobre μ
        double[] f = new double[lambda.length];
        for (int it = 0; it < 200; it++) {
            double mu = Math.sqrt(lo * hi);
            double total = assign(lambda, mu, f);
            if (total > budget) lo = mu; else hi = mu;
        }
        assign(lambda, hi, f);
        return f;
    }

    private static double assign(double[] lambda, double mu, double[] f) {
        double total = 0;
        for (int i = 0; i < lambda.length; i++) {
            double target = mu * lambda[i];                 // 1 − e^(−x)(1+x) = μλ
            if (target >= 1) { f[i] = 0; continue; }
            double a = 0, b = 200;
            for (int k = 0; k < 80; k++) {
                double x = (a + b) / 2;
                if (1 - Math.exp(-x) * (1 + x) < target) a = x; else b = x;
            }
            double x = (a + b) / 2;
            f[i] = x < 1e-12 ? 0 : lambda[i] / x;
            total += f[i];
        }
        return total;
    }

    /** Monte Carlo da política uniforme, para conferir a fórmula. */
    static double simulateUniform(double[] lambda, double visitsPerDay, int days, long seed) {
        Random r = new Random(seed);
        double interval = 1 / visitsPerDay, freshTime = 0;
        int sample = Math.min(lambda.length, 2_000);
        for (int i = 0; i < sample; i++) {
            double t = 0, nextChange = exp(r, lambda[i]), lastVisit = r.nextDouble() * interval - interval;
            double nextVisit = lastVisit + interval;
            boolean fresh = true;
            while (t < days) {
                double ev = Math.min(nextChange, nextVisit);
                if (ev > days) ev = days;
                if (fresh) freshTime += ev - t;
                t = ev;
                if (t >= days) break;
                if (nextChange <= nextVisit) { fresh = false; nextChange = t + exp(r, lambda[i]); }
                else { fresh = true; nextVisit = t + interval; }
            }
        }
        return freshTime / (sample * (double) days);
    }

    private static double exp(Random r, double rate) {
        return -Math.log(1 - r.nextDouble()) / rate;
    }
}
