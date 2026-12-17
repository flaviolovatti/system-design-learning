package systemdesign.resilience.chaos;

/**
 * Modelo de fluxo (sem sorteio) de uma tempestade de retries: frontend → checkout → pagamentos.
 *
 * <p>Premissas declaradas:
 * <ul>
 *   <li>1.000 pedidos/s originais; pagamentos aguenta 1.200 chamadas/s.</li>
 *   <li>Acima da capacidade o serviço degrada (fila, contenção, trabalho feito para clientes que já desistiram):
 *       a vazão útil cai 50% da capacidade a cada 100% de sobrecarga, com piso de 30%.</li>
 *   <li>Os clientes reagem com um segundo de atraso: a carga do segundo t usa a taxa de erro do segundo t-1.</li>
 *   <li>Cada camada repete até {@code attempts-1} vezes; com orçamento, as repetições de uma camada ficam limitadas
 *       a {@code budget} × primeiras tentativas.</li>
 * </ul>
 */
final class RetryStorm {

    static final double BASE = 1000, CAP = 1200;
    static final int T = 900, INJ_START = 60, INJ_END = 120;

    final String name;
    final int inner, outer;
    final double budget; // < 0 = sem orçamento
    final int fixAt;     // segundo em que os retries são desligados (-1 = nunca)
    final double injErr;

    final double[] load = new double[T], success = new double[T];

    RetryStorm(String name, int inner, int outer, double budget, int fixAt, double injErr) {
        this.name = name; this.inner = inner; this.outer = outer; this.budget = budget; this.fixAt = fixAt; this.injErr = injErr;
    }

    static double usefulCapacity(double l) {
        if (l <= CAP) return CAP;
        double over = l / CAP - 1;
        return Math.max(CAP * 0.3, CAP * (1 - 0.5 * over));
    }

    /** {tentativas por chamada, probabilidade de a chamada falhar depois das tentativas}. */
    static double[] layer(double e, int attempts, double budget) {
        double a = 0, p = 1;
        for (int i = 0; i < attempts; i++) { a += p; p *= e; }
        double fail = p;
        if (budget >= 0 && a - 1 > budget) {
            a = 1 + budget;
            fail = e - budget * (1 - e);
        }
        return new double[]{a, fail};
    }

    RetryStorm run() {
        double e = 0;
        for (int t = 0; t < T; t++) {
            boolean fixed = fixAt >= 0 && t >= fixAt;
            int in = fixed ? 1 : inner, out = fixed ? 1 : outer;
            double[] l1 = layer(e, in, budget);
            double[] l2 = layer(l1[1], out, budget);
            double l = BASE * l1[0] * l2[0];
            double p = (t >= INJ_START && t < INJ_END) ? injErr : 0;
            double served = Math.min(1.0, usefulCapacity(l) / l);
            e = 1 - (1 - p) * served;
            double[] n1 = layer(e, in, budget);
            double[] n2 = layer(n1[1], out, budget);
            load[t] = l;
            success[t] = 1 - n2[1];
        }
        return this;
    }

    double peakLoad() { double m = 0; for (double x : load) m = Math.max(m, x); return m; }

    double avgSuccess(int a, int b) { double s = 0; for (int t = a; t < b; t++) s += success[t]; return s / (b - a); }

    /** Segundos após o fim da injeção até o sucesso voltar a ≥ 99%; -1 se não volta. */
    int recovery() {
        for (int t = INJ_END; t < T; t++) if (success[t] >= 0.99) return t - INJ_END;
        return -1;
    }
}
