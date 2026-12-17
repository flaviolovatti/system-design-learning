package systemdesign.observability.slo;

/**
 * Um dia do mesmo serviço medido de cinco jeitos. Tudo é contagem esperada por minuto, sem sorteio.
 * Dois problemas acontecem no dia: o banco fica lento das 10:00 às 10:40 (30% das respostas passam de 300 ms,
 * mas voltam 200) e a CDN/DNS perde 60% das requisições das 15:00 às 15:25 (elas nunca chegam ao balanceador).
 */
final class SliModel {

    static final double HEALTH_RPM = 200, C4XX = 0.03, C5XX = 0.0005, SLOW_BASE = 0.005, SLOW_DB = 0.30,
            LOST = 0.60, CLIENT_NOISE = 0.003;
    static final int DB_FROM = 600, DB_TO = 640, CDN_FROM = 900, CDN_TO = 925;
    static final int PROBES_PER_MIN = 3, PROBES_FAILING_IN_CDN = 2;

    /** Bons e válidos acumulados de cada definição de SLI. */
    static final class Count {
        double good, valid;

        void add(double g, double v) {
            good += g;
            valid += v;
        }

        double sli() {
            return good / valid;
        }
    }

    static final String[] NAMES = {
            "balanceador, ingênuo (tudo conta, 4xx é erro)",
            "balanceador, bons/válidos (sem health check, sem 4xx)",
            "balanceador, válida E abaixo de 300 ms",
            "cliente (RUM): o que chegou ao navegador",
            "sintético: 3 sondas/min no /health"};

    /** [definição][0 = dia inteiro, 1 = durante banco lento, 2 = durante a CDN fora]. */
    static Count[][] measure() {
        Count[][] c = new Count[5][3];
        for (int i = 0; i < 5; i++) for (int j = 0; j < 3; j++) c[i][j] = new Count();
        for (int m = 0; m < Timeline.DAY; m++) {
            boolean db = m >= DB_FROM && m < DB_TO, cdn = m >= CDN_FROM && m < CDN_TO;
            double user = Timeline.rpm(m);
            double lost = cdn ? user * LOST : 0;
            double reach = user - lost;
            double c4 = reach * C4XX, c5 = reach * C5XX;
            double ok = reach - c4 - c5;
            double slow = ok * (db ? SLOW_DB : SLOW_BASE);
            double noise = reach * CLIENT_NOISE;
            double probesBad = cdn ? PROBES_FAILING_IN_CDN : 0;
            double[][] gv = {
                    {reach + HEALTH_RPM - c4 - c5, reach + HEALTH_RPM},
                    {reach - c4 - c5, reach - c4},
                    {reach - c4 - c5 - slow, reach - c4},
                    {reach - c4 - c5 - noise, user - c4},
                    {PROBES_PER_MIN - probesBad, PROBES_PER_MIN}};
            for (int i = 0; i < 5; i++) {
                c[i][0].add(gv[i][0], gv[i][1]);
                if (db) c[i][1].add(gv[i][0], gv[i][1]);
                if (cdn) c[i][2].add(gv[i][0], gv[i][1]);
            }
        }
        return c;
    }
}
