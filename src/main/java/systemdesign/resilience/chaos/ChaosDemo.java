package systemdesign.resilience.chaos;

import static systemdesign.common.Console.title;

import java.util.Locale;

/**
 * Chaos engineering em 8 cenários. Acompanhe junto com docs/resilience/92-chaos-engineering.html.
 * Premissas de cada modelo estão declaradas em {@link Experiment}, {@link RetryStorm}, {@link ColdCache},
 * {@link ZoneLoss} e {@link Program}. Tudo é determinístico: sementes fixas, sem relógio real.
 */
public class ChaosDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_noise();
        scenario2_nonCritical();
        scenario3_blastRadius();
        scenario4_retryStorm();
        scenario5_coldCache();
        scenario6_fallbacks();
        scenario7_zoneLoss();
        scenario8_cadence();
    }

    static String pct(double v) { return String.format("%.2f%%", 100 * v); }
    static String n0(double v) { return String.format("%,.0f", v); }

    // ---------------------------------------------------------------- 1
    static void scenario1_noise() {
        title("Cenário 1 — Hipótese de estado estável e ruído: A/A e poder de detecção (1% do tráfego, 240 s, 200 sementes)");
        System.out.println("  Hipótese: \"a taxa de erro do grupo experimento não passa a do controle em mais de δ\".");
        System.out.println("  Guarda relativa avaliada a cada segundo numa janela de 30 s; erro de fundo 0,2% nos dois grupos.");
        System.out.println();
        System.out.println("  A/A (nenhuma falha de verdade) — experimentos abortados à toa:");
        System.out.printf("  %-8s %10s %10s %10s%n", "δ", "minN=0", "minN=200", "minN=1000");
        double[] deltas = {0.005, 0.01, 0.02};
        int[] mins = {0, 200, 1000};
        for (double d : deltas) {
            StringBuilder sb = new StringBuilder(String.format("  %-8s", String.format("%.1f pp", d * 100)));
            for (int m : mins) sb.append(String.format(" %10s", pct(aborts(0, d, m) / 200.0)));
            System.out.println(sb);
        }
        System.out.println();
        System.out.println("  Falha real (erro extra no experimento) com δ = 1 pp, minN = 200 — detectada e segundos até abortar:");
        System.out.printf("  %-14s %10s %18s%n", "efeito real", "detectada", "tempo médio (s)");
        for (double x : new double[]{0.005, 0.01, 0.02, 0.05}) {
            int det = 0; long sumT = 0;
            for (int s = 1; s <= 200; s++) {
                Experiment e = aa(s, 0.01, 200); e.extraErr = x; e.run();
                if (e.abortAt >= 0) { det++; sumT += e.abortAt - Experiment.START; }
            }
            System.out.printf("  %-14s %10s %18s%n", String.format("+%.1f pp", x * 100), pct(det / 200.0),
                    det == 0 ? "—" : String.format("%.1f", (double) sumT / det));
        }
        System.out.println("  → δ apertado sem amostra mínima aborta por ruído; amostra mínima grande demora a ver efeito pequeno.");
    }

    static Experiment aa(int seed, double delta, int minN) {
        Experiment e = new Experiment();
        e.fault = Experiment.Fault.ERR; e.extraErr = 0; e.stages = new double[]{0.01, 0.01, 0.01, 0.01};
        e.guard = Experiment.Guard.REL; e.delta = delta; e.minN = minN; e.seed = seed;
        return e;
    }

    static int aborts(double extra, double delta, int minN) {
        int c = 0;
        for (int s = 1; s <= 200; s++) { Experiment e = aa(s, delta, minN); e.extraErr = extra; e.run(); if (e.abortAt >= 0) c++; }
        return c;
    }

    // ---------------------------------------------------------------- 2
    static void scenario2_nonCritical() {
        title("Cenário 2 — A dependência \"não crítica\" que derruba tudo (recomendação +2 s em 30% do tráfego, 120 s, sem guarda)");
        System.out.println("  Pool compartilhado de 600 threads; deadline do cliente 1.000 ms.");
        System.out.printf("  %-34s %9s %12s %12s %10s %10s%n", "configuração", "threads", "sucesso exp", "sucesso ctl", "degradadas", "503");
        Object[][] rows = {
            {"sem timeout", Experiment.Fault.LAT2000, 0, true},
            {"timeout 1.500 ms (> deadline)", Experiment.Fault.LAT2000, 1500, true},
            {"timeout 200 ms + fallback", Experiment.Fault.LAT2000, 200, true},
            {"timeout 200 ms + fallback quebrado", Experiment.Fault.LAT2000, 200, false},
            {"+300 ms, timeout 200 ms + fallback", Experiment.Fault.LAT300, 200, true},
            {"+300 ms, sem timeout", Experiment.Fault.LAT300, 0, true},
        };
        for (Object[] r : rows) {
            Experiment e = new Experiment();
            e.fault = (Experiment.Fault) r[1]; e.timeoutMs = (int) r[2]; e.fallbackOk = (boolean) r[3];
            e.stages = new double[]{0.30, 0.30}; e.guard = Experiment.Guard.NONE;
            e.run();
            long eN = e.totalExpN(), cN = e.totalCtlN();
            System.out.printf("  %-34s %9s %12s %12s %10s %10s%n", r[0], n0(e.demandSeries[Experiment.START]),
                    pct(1 - (double) e.totalExpErr() / eN), pct(1 - (double) e.totalCtlErr() / cN),
                    n0(e.totalDegraded()), n0(e.totalRejected()));
        }
        System.out.println("  → sem timeout (ou com timeout maior que o do chamador) a falha de uma dependência opcional");
        System.out.println("    esgota o pool e o controle também cai: o raio de explosão passou do grupo experimento.");
    }

    // ---------------------------------------------------------------- 3
    static void scenario3_blastRadius() {
        title("Cenário 3 — Raio de explosão progressivo e guardas (recomendação +2 s, sem timeout; semente 42)");
        System.out.println("  Plano progressivo: 1% → 5% → 25% → 100%, 60 s cada, a partir de t = 30 s; rollback 3 s após abortar.");
        System.out.println("  Guarda relativa: experimento − controle > 1 pp com ≥ 200 requisições na janela de 30 s.");
        System.out.println("  Guarda de SLO: sucesso total < 99% nos últimos 10 s.");
        System.out.printf("  %-12s %-28s %10s %8s %10s %14s %14s%n", "plano", "guarda", "abortou", "motivo", "fração máx", "erros a mais", "503 do pool");
        for (double[] plan : new double[][]{Experiment.PROGRESSIVE, Experiment.DIRECT}) {
            for (Experiment.Guard g : Experiment.Guard.values()) {
                Experiment e = new Experiment();
                e.stages = plan; e.guard = g; e.run();
                Experiment b = e.baseline();
                long ctlExtra = e.totalRejected();
                System.out.printf("  %-12s %-28s %10s %8s %10s %14s %14s%n", plan == Experiment.PROGRESSIVE ? "progressivo" : "direto 100%",
                        g.label, e.abortAt < 0 ? "não" : "t = " + e.abortAt + " s", e.abortAt < 0 ? "—" : e.abortReason,
                        String.format("%.0f%%", e.maxFraction * 100), n0(e.totalErr() - b.totalErr()), n0(ctlExtra));
            }
        }
        Experiment ok = new Experiment();
        ok.timeoutMs = 200; ok.run();
        Experiment okb = ok.baseline();
        System.out.printf("  Com timeout 200 ms + fallback, progressivo + SLO: abortou %s, fração máx %.0f%%, erros a mais %s, degradadas %s%n",
                ok.abortAt < 0 ? "não" : "t = " + ok.abortAt, ok.maxFraction * 100, n0(ok.totalErr() - okb.totalErr()), n0(ok.totalDegraded()));
        System.out.println("  → hipótese confirmada: a página degrada sem falhar. É esse o resultado que se quer ver.");
    }

    // ---------------------------------------------------------------- 4
    static void scenario4_retryStorm() {
        title("Cenário 4 — Tempestade de retries: 30% de erro em pagamentos por 60 s (t = 60…120 s)");
        System.out.println("  1.000 pedidos/s; pagamentos aguenta 1.200/s e degrada acima disso (piso de 30% da capacidade).");
        System.out.printf("  %-40s %12s %14s %14s %16s%n", "política", "pico (ch/s)", "sucesso injeção", "sucesso t=300", "recupera após");
        RetryStorm[] rs = {
            new RetryStorm("sem retry", 1, 1, -1, -1, 0.3),
            new RetryStorm("3 retries só no checkout", 4, 1, -1, -1, 0.3),
            new RetryStorm("3 retries em 2 camadas", 4, 4, -1, -1, 0.3),
            new RetryStorm("2 camadas, orçamento de 10%", 4, 4, 0.10, -1, 0.3),
            new RetryStorm("2 camadas, retries desligados em t = 300 s", 4, 4, -1, 300, 0.3),
        };
        for (RetryStorm r : rs) {
            r.run();
            int rec = r.recovery();
            System.out.printf("  %-40s %12s %14s %14s %16s%n", r.name, n0(r.peakLoad()), pct(r.avgSuccess(RetryStorm.INJ_START, RetryStorm.INJ_END)),
                    pct(r.success[300]), rec < 0 ? "não volta (13 min)" : rec + " s");
        }
        System.out.println("  → abortar o experimento (tirar a falha) não basta quando o sistema fica metaestável:");
        System.out.println("    a própria carga de retries mantém pagamentos acima da capacidade.");
    }

    // ---------------------------------------------------------------- 5
    static void scenario5_coldCache() {
        title("Cenário 5 — Cache frio após reiniciar (2.000 leituras/s, banco aguenta 400/s, TTL 300 s)");
        System.out.printf("  %-42s %10s %12s %12s %14s %16s%n", "variante", "hit 1º min", "erros 1º min", "erros 10 min", "pico no banco", "estável a partir");
        double steady = 0;
        for (ColdCache.Variant v : ColdCache.Variant.values()) {
            ColdCache c = new ColdCache(v).run();
            steady = c.steadyHit;
            int peak = 0; for (int x : c.dbLoad) peak = Math.max(peak, x);
            int q = c.quietAfter();
            System.out.printf("  %-42s %10s %12s %12s %14s %16s%n", v.label, pct(c.hitIn(0, 60)), n0(c.errorsIn(0, 60)), n0(c.errorsIn(0, ColdCache.T)),
                    n0(peak) + "/s", q < 0 ? "nunca" : "t = " + q + " s");
        }
        System.out.printf("  hit ratio em regime (5 min antes da falha): %s%n", pct(steady));
        System.out.println("  → o teste de \"o cache caiu, e daí?\" é sobre o banco: com 90% de hit, ele foi dimensionado para os 10% que faltam.");
    }

    // ---------------------------------------------------------------- 6
    static void scenario6_fallbacks() {
        title("Cenário 6 — Fallbacks que nunca rodaram (6 dependências, 90 dias de produção × 1 experimento cada)");
        int[] real = Program.realFailures(90, 11);
        System.out.println("  Falhas reais: ~1 a cada 200 dias por dependência (premissa). Experimento: 1% do tráfego, guarda a 200 requisições.");
        System.out.printf("  %-24s %-34s %14s %-16s %16s%n", "dependência", "fallback", "falhas em 90 d", "experimento", "req. afetadas");
        int broken = 0, neverRan = 0;
        for (int i = 0; i < Program.DEPS.length; i++) {
            Program.Dependency d = Program.DEPS[i];
            Experiment e = new Experiment();
            e.fault = Experiment.Fault.DOWN; e.timeoutMs = 200; e.fallbackOk = d.defect() == null;
            e.stages = new double[]{0.01}; e.guard = Experiment.Guard.REL_ABS; e.seed = 100 + i;
            e.run();
            Experiment b = e.baseline();
            long affected = e.totalErr() - b.totalErr();
            if (d.defect() != null) broken++;
            if (real[i] == 0) neverRan++;
            System.out.printf("  %-24s %-34s %14d %-16s %16s%n", d.name(), d.fallback(), real[i],
                    d.defect() == null ? "ok" : "QUEBRADO", d.defect() == null ? "0" : n0(affected));
        }
        System.out.printf("  %d de 6 fallbacks nunca foram exercitados em 90 dias; %d de 6 estavam quebrados.%n", neverRan, broken);
        for (Program.Dependency d : Program.DEPS) if (d.defect() != null) System.out.printf("    - %s: %s%n", d.name(), d.defect());
        System.out.println("  → código que só roda no dia ruim precisa de um dia ruim de mentira, pequeno e com hora marcada.");
    }

    // ---------------------------------------------------------------- 7
    static void scenario7_zoneLoss() {
        title("Cenário 7 — Perda de uma zona (3 zonas × 1.000 req/s; health check tira a zona em 30 s; 15 min de janela)");
        System.out.printf("  %-12s %-32s %18s %18s %14s%n", "utilização", "reação", "perdidas (30 s)", "perdidas depois", "segundos ruins");
        for (double u : new double[]{0.50, 2.0 / 3, 0.75, 0.80}) {
            int[][] cfgs = u <= 2.0 / 3 + 1e-9 ? new int[][]{{-1, 0}} : new int[][]{{-1, 0}, {300, 40}, {300, 22}};
            for (int[] cfg : cfgs) {
                ZoneLoss z = new ZoneLoss(u, 30, cfg[0], cfg[1]).run();
                String reac = cfg[0] < 0 ? "sem autoscaling" : "autoscaling 5 min, cota " + cfg[1] + " inst.";
                System.out.printf("  %-12s %-32s %18s %18s %14d%n", String.format("%.1f%%", u * 100), reac, n0(z.failedDetect), n0(z.failed - z.failedDetect), z.secondsBad);
            }
        }
        System.out.println("  → N+1 com 3 zonas é rodar a ≤ 66,7%: acima disso, perder uma zona derruba as outras duas;");
        System.out.println("    autoscaling só ajuda depois do boot e se a cota permitir (o game day é onde se descobre a cota).");
    }

    // ---------------------------------------------------------------- 8
    static void scenario8_cadence() {
        title("Cenário 8 — Game day trimestral × experimentos contínuos (média de 1.000 anos simulados)");
        System.out.println("  Premissas: 3% dos dias introduzem um defeito latente; um evento real expõe cada defeito vivo com 1/45 por dia;");
        System.out.println("  game day acha 80% dos defeitos vivos; experimento semanal acha 60%; caos no CI pega 50% na entrada.");
        System.out.printf("  %-38s %12s %14s %16s %14s%n", "estratégia", "defeitos/ano", "achados/ano", "incidentes/ano", "dias-defeito");
        for (Program.Strategy s : Program.Strategy.values()) {
            Program.Year y = Program.simulate(s, 1000, 92);
            System.out.printf("  %-38s %12s %14s %16s %14s%n", s.label, String.format("%.2f", y.introduced()), String.format("%.2f", y.found()),
                    String.format("%.2f", y.incidents()), String.format("%.1f", y.defectDays()));
        }
        System.out.println("  → o que reduz incidente é encurtar a vida do defeito: frequência vence profundidade.");
    }
}
