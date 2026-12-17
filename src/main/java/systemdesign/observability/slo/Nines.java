package systemdesign.observability.slo;

/** Conta de padeiro do error budget: quanto cabe de falha em cada alvo e janela. */
final class Nines {

    private Nines() {
    }

    /** Minutos de indisponibilidade permitidos numa janela de {@code days} dias. */
    static double budgetMinutes(double target, int days) {
        return (1 - target) * days * 1440.0;
    }

    /** Requisições que podem falhar numa janela, dado o tráfego médio em req/s. */
    static long budgetRequests(double target, int days, double reqPerSec) {
        return Math.round((1 - target) * days * 86_400.0 * reqPerSec);
    }

    /** Disponibilidade de uma cadeia em série: todas as dependências precisam responder. */
    static double serial(double... parts) {
        double a = 1;
        for (double p : parts) a *= p;
        return a;
    }

    /** Disponibilidade de cópias redundantes e independentes: basta uma responder. */
    static double redundant(double each, int copies) {
        return 1 - Math.pow(1 - each, copies);
    }
}
