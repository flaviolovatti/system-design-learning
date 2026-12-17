package systemdesign.observability.slo;

import java.util.List;

/**
 * Bancada de alertas: 30 dias de tráfego minuto a minuto, com cinco incidentes conhecidos,
 * um pequeno pico diário de deploy às 14h e um erro de fundo. Tudo é valor esperado
 * (sem sorteio), para que a página reproduza a mesma conta no navegador.
 */
final class Timeline {

    static final int DAY = 1440, DAYS = 30, N = DAY * DAYS;
    static final double DAY_RPM = 8_000, NIGHT_RPM = 3_000;
    static final double BASE = 0.0002;
    static final int BLIP_AT = 14 * 60, BLIP_LEN = 4;
    static final double BLIP_RATE = 0.02;

    /** Um incidente: começa no minuto {@code start}, dura {@code len} minutos a uma taxa de erro fixa. */
    record Incident(String id, String label, int start, int len, double rate, boolean shouldPage) {
        int end() {
            return start + len;
        }
    }

    static final List<Incident> INCIDENTS = List.of(
            new Incident("A", "queda total por 10 min", 1 * DAY + 600, 10, 1.0, true),
            new Incident("E", "pico de 5% por 2 min", 4 * DAY + 600, 2, 0.05, false),
            new Incident("B", "2% de erro por 6 h", 7 * DAY + 600, 360, 0.02, true),
            new Incident("C", "0,5% de erro por 3 dias", 11 * DAY, 3 * DAY, 0.005, true),
            new Incident("D", "0,2% de erro por 8 dias", 18 * DAY, 8 * DAY, 0.002, true));

    final double[] req = new double[N], err = new double[N];

    Timeline(List<Incident> incidents, boolean blips) {
        for (int m = 0; m < N; m++) {
            req[m] = rpm(m);
            double rate = BASE;
            int t = m % DAY;
            if (blips && t >= BLIP_AT && t < BLIP_AT + BLIP_LEN) rate = Math.max(rate, BLIP_RATE);
            for (Incident i : incidents) if (m >= i.start() && m < i.end()) rate = Math.max(rate, i.rate());
            err[m] = req[m] * rate;
        }
    }

    static double rpm(int m) {
        int h = (m % DAY) / 60;
        return h >= 8 && h < 22 ? DAY_RPM : NIGHT_RPM;
    }

    double totalRequests() {
        double s = 0;
        for (double r : req) s += r;
        return s;
    }

    /** Erros cometidos entre os minutos {@code from} (inclusive) e {@code to} (exclusive). */
    double errors(int from, int to) {
        double s = 0;
        for (int m = from; m < to; m++) s += err[m];
        return s;
    }

    /** Erros acima do fundo e do pico diário que o incidente sozinho acrescenta. */
    double incidentErrors(Incident i) {
        Timeline without = new Timeline(List.of(), true);
        return errors(i.start(), i.end()) - without.errors(i.start(), i.end());
    }

    static String when(int m) {
        return String.format("dia %d %02d:%02d", m / DAY + 1, (m % DAY) / 60, m % 60);
    }
}
