package systemdesign.observability.slo;

/**
 * Taxa de queima: quantas vezes mais rápido que o permitido o budget está sendo gasto.
 * Burn 1 gasta o budget inteiro exatamente no fim da janela do SLO; burn 14,4 gasta 2% dele em 1 hora.
 * Somas de prefixo deixam qualquer janela custar O(1).
 */
final class Burn {

    final double[] pr, pe;
    final double budget;

    Burn(double[] req, double[] err, double slo) {
        pr = new double[req.length + 1];
        pe = new double[req.length + 1];
        for (int m = 0; m < req.length; m++) {
            pr[m + 1] = pr[m] + req[m];
            pe[m + 1] = pe[m] + err[m];
        }
        budget = 1 - slo;
    }

    /** Taxa de erro na janela de {@code w} minutos que termina no minuto {@code m} (antes do início conta como limpo). */
    double ratio(int m, int w) {
        int a = Math.max(0, m - w + 1);
        double r = pr[m + 1] - pr[a];
        return r == 0 ? 0 : (pe[m + 1] - pe[a]) / r;
    }

    double burn(int m, int w) {
        return ratio(m, w) / budget;
    }

    double errorsIn(int m, int w) {
        int a = Math.max(0, m - w + 1);
        return pe[m + 1] - pe[a];
    }
}
