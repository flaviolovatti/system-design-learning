package systemdesign.observability.slo;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de SLOs, error budgets e alertas em 8 cenários.
 * Acompanhe a saída junto com docs/observability/95-slo-error-budgets.html.
 */
public class SloDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_nines();
        scenario2_sli();
        scenario3_windows();
        scenario4_policy();
        scenario5_alerts();
        scenario6_lowTraffic();
        scenario7_composite();
        scenario8_sla();
    }

    // ------------------------------------------------------------------ 1
    static void scenario1_nines() {
        title("Cenário 1 — Quanto cabe em cada alvo: minutos e requisições de budget");
        double[] targets = {0.99, 0.995, 0.999, 0.9995, 0.9999, 0.99999};
        System.out.println("  alvo       30 dias      28 dias     7 dias     1 dia    falhas em 30 dias a 1.000 req/s");
        for (double t : targets) {
            System.out.printf("  %-8s %9s %12s %10s %9s    %,d%n", pct(t, t >= 0.99999 ? 3 : 2),
                    dur(Nines.budgetMinutes(t, 30)), dur(Nines.budgetMinutes(t, 28)),
                    dur(Nines.budgetMinutes(t, 7)), dur(Nines.budgetMinutes(t, 1)),
                    Nines.budgetRequests(t, 30, 1_000));
        }
        double b999 = Nines.budgetMinutes(0.999, 30), b9999 = Nines.budgetMinutes(0.9999, 30);
        System.out.printf("  uma queda de 20 min consome %.0f%% do budget de 99,9%% e %.0f%% do de 99,99%%%n",
                100 * 20 / b999, 100 * 20 / b9999);
        System.out.printf("  com 99,99%% (%.2f min/mês), uma queda detectada em 5 min e revertida em mais 5 já gasta %.0f%% do budget%n", b9999, 100 * 10 / b9999);
        System.out.println("  » Cada nove a mais divide o budget por 10: de 99,9 para 99,99 sai de 43 para 4 minutos por mês.");
    }

    // ------------------------------------------------------------------ 2
    static void scenario2_sli() {
        title("Cenário 2 — O mesmo dia medido de cinco jeitos: o SLI decide o que é falha");
        System.out.println("  premissas: 8.000 req/min das 8h às 22h e 3.000 no resto; 200 health checks/min; 3% de 4xx;");
        System.out.println("  0,05% de 5xx; banco lento 10:00–10:40 (30% acima de 300 ms); CDN perde 60% das 15:00 às 15:25");
        SliModel.Count[][] c = SliModel.measure();
        System.out.println("  definição                                                dia inteiro   banco lento   CDN fora");
        for (int i = 0; i < c.length; i++)
            System.out.printf("  %-55s %10s %13s %10s%n", SliModel.NAMES[i], pct(c[i][0].sli(), 3), pct(c[i][1].sli(), 3), pct(c[i][2].sli(), 3));
        System.out.printf("  só os 4xx levam o SLI ingênuo a %s: o alvo de 99,9%% fica impossível por culpa do cliente%n", pct(c[0][0].sli(), 2));
        System.out.printf("  requisições que nunca chegaram ao balanceador: %,.0f (o balanceador marca %s durante a CDN fora)%n",
                Timeline.DAY_RPM * SliModel.LOST * (SliModel.CDN_TO - SliModel.CDN_FROM), pct(c[1][2].sli(), 2));
        System.out.printf("  RUM inclui %.1f%% de falhas de rede do próprio usuário: piso de %s mesmo num dia perfeito%n",
                100 * SliModel.CLIENT_NOISE, pct(1 - SliModel.C5XX - SliModel.CLIENT_NOISE, 2));
        System.out.printf("  a sonda sintética tem resolução de 1/%d = %s por falha e nunca toca o banco%n",
                SliModel.PROBES_PER_MIN * Timeline.DAY, pct(1.0 / (SliModel.PROBES_PER_MIN * Timeline.DAY), 3));
        System.out.println("  » Bons/válidos no balanceador é a base; latência por limiar pega o banco lento; RUM e sintético pegam o que não chega.");
    }

    // ------------------------------------------------------------------ 3
    static void scenario3_windows() {
        title("Cenário 3 — Janela rolante × mês calendário: duas quedas em seis dias");
        int[] monthLen = {31, 28, 31};
        String[] month = {"jan", "fev", "mar"};
        int days = 90;
        double[] down = new double[days];
        down[28] = 35;  // 29 de janeiro
        down[33] = 25;  // 3 de fevereiro
        System.out.println("  premissas: SLO 99,9%; tráfego uniforme; 35 min de queda em 29/jan e 25 min em 3/fev");
        int start = 0;
        for (int i = 0; i < 2; i++) {
            double s = 0;
            for (int d = start; d < start + monthLen[i]; d++) s += down[d];
            double b = Nines.budgetMinutes(0.999, monthLen[i]);
            System.out.printf("  calendário %s: %.0f de %.2f min usados (%.0f%%) → %s%n", month[i], s, b, 100 * s / b, s <= b ? "SLO cumprido" : "SLO violado");
            start += monthLen[i];
        }
        for (int w : new int[]{30, 28}) {
            double b = Nines.budgetMinutes(0.999, w);
            int violated = 0, first = -1, last = -1;
            double max = 0;
            for (int d = 0; d < days; d++) {
                double s = 0;
                for (int i = Math.max(0, d - w + 1); i <= d; i++) s += down[i];
                max = Math.max(max, s);
                if (s > b) {
                    violated++;
                    if (first < 0) first = d;
                    last = d;
                }
            }
            System.out.printf("  rolante %d dias: pico de %.0f min (%.0f%% do budget de %.2f) · %d dias violado (%s a %s)%n",
                    w, max, 100 * max / b, b, violated, date(first, monthLen, month), date(last, monthLen, month));
        }
        System.out.printf("  em 1/fev o calendário volta a 100%% de budget; a janela rolante ainda carrega os 35 min de 29/jan%n");
        System.out.println("  » O calendário zera a memória na virada do mês; o usuário não. A rolante mede o que ele sentiu nos últimos 30 dias.");
    }

    static String date(int d, int[] len, String[] month) {
        int i = 0;
        while (d >= len[i]) d -= len[i++];
        return (d + 1) + "/" + month[i];
    }

    // ------------------------------------------------------------------ 4
    static void scenario4_policy() {
        title("Cenário 4 — Política de error budget: 90 dias, 3 deploys por dia");
        System.out.printf("  premissas: 5%% dos deploys são ruins (20%% de erro por 30 min = %.1f min de queda equivalentes);%n", Policy.BAD_RATE * Policy.BAD_MIN);
        System.out.printf("  fundo de 0,02%% (%.2f min/dia); queda de infraestrutura de 25 min no dia 41; budget de %.1f min em 30 dias%n",
                Policy.BASE_PER_DAY, Policy.BUDGET);
        System.out.printf("  sorteio fixo (semente 95): %d dos %d deploys possíveis seriam ruins%n", Policy.badSlots(), Policy.BAD.length);
        String[] names = {"sem política", "congela ao estourar", "congela + canário acima de 50%", "canário sempre (5% do tráfego)"};
        System.out.println("  política                           deploys   ruins   dias congelados   dias violado   pico do budget");
        for (Policy.Kind k : Policy.Kind.values()) {
            Policy.Result r = Policy.run(k);
            System.out.printf("  %-34s %7d %7d %17d %14d %15s%n", names[k.ordinal()], r.shipped(), r.badShipped(), r.frozenDays(), r.violatedDays(), pct(r.maxUsed(), 0));
        }
        System.out.println("  » Congelar só limita o estrago depois do estouro; reduzir o raio de cada deploy é o que protege o budget sem parar o time.");
    }

    // ------------------------------------------------------------------ 5
    static void scenario5_alerts() {
        title("Cenário 5 — Bancada de alertas: cinco incidentes, 30 dias, SLO de 99,9%");
        Timeline t = new Timeline(Timeline.INCIDENTS, true);
        Burn b = new Burn(t.req, t.err, 0.999);
        double budgetErr = 0.001 * t.totalRequests();
        System.out.printf("  premissas: 8.000 req/min de dia e 3.000 à noite (%,.0f req em 30 dias, budget de %,.0f erros);%n", t.totalRequests(), budgetErr);
        System.out.println("  erro de fundo 0,02%; todo dia às 14:00 um deploy faz 2% de erro por 4 min; janelas começam limpas");
        for (Timeline.Incident i : Timeline.INCIDENTS)
            System.out.printf("  %s %-25s %s · burn %5.1f · consome %5.1f%% do budget%s%n", i.id(), i.label(), Timeline.when(i.start()),
                    i.rate() / 0.001, 100 * t.incidentErrors(i) / budgetErr, i.shouldPage() ? "" : "  (não deveria acordar ninguém)");
        Timeline base = new Timeline(List.of(), true);
        Burn bb = new Burn(base.req, base.err, 0.999);
        List<Timeline.Incident> noise = new ArrayList<>();
        for (Timeline.Incident i : Timeline.INCIDENTS) if (!i.shouldPage()) noise.add(i);
        Timeline quiet = new Timeline(noise, true);
        Burn bq = new Burn(quiet.req, quiet.err, 0.999);
        String[] order = {"A", "B", "C", "D", "E"};
        System.out.println();
        System.out.println("  tempo até alertar (— = não alerta); alarmes falsos = disparos em 30 dias só com fundo, deploy das 14h e E");
        System.out.println("  regra                             A          B          C          D          E        reset de A  falsos");
        for (Rules.Rule r : Rules.bench()) {
            StringBuilder sb = new StringBuilder();
            for (String id : order) {
                Timeline.Incident i = incident(id);
                int m = detect(r, b, bb, i);
                sb.append(String.format(" %-10s", m < 0 ? "—" : (i.shouldPage() ? dur(m - i.start() + 1) : "dispara")));
            }
            Timeline.Incident a = incident("A");
            int ma = detect(r, b, bb, a);
            String reset = "—";
            if (ma >= 0) {
                int e = ma;
                while (e < Timeline.N && r.fires(b, e)) e++;
                reset = dur(Math.max(0, e - a.end()));
            }
            System.out.printf("  %-32s%s %10s %7d%n", r.name(), sb, reset, Rules.episodes(r, bq, Timeline.N).size());
        }
        System.out.println();
        System.out.println("  budget já gasto quando a regra multi-janela avisa (page para A e B, ticket para C e D):");
        for (String id : new String[]{"A", "B", "C", "D"}) {
            Timeline.Incident i = incident(id);
            Rules.Rule r = i.rate() >= 0.006 ? Rules.PAGE : Rules.TICKET;
            int m = detect(r, b, bb, i);
            double spent = t.errors(i.start(), m + 1) - base.errors(i.start(), m + 1);
            System.out.printf("  %s: %s após o início, %.1f%% do budget gasto até ali (de %.1f%% que o incidente inteiro gasta)%n",
                    i.id(), dur(m - i.start() + 1), 100 * spent / budgetErr, 100 * t.incidentErrors(i) / budgetErr);
        }
        System.out.println("  » Limiar fixo acorda todo dia às 14h, só vê C por sorte (somado ao deploy das 14h) e não vê D; erro > SLO dispara por tudo;");
        System.out.println("    multi-janela pega A e B, vira ticket para C e D, ignora E e o deploy das 14h, e solta A na metade do tempo.");
    }

    static Timeline.Incident incident(String id) {
        for (Timeline.Incident i : Timeline.INCIDENTS) if (i.id().equals(id)) return i;
        throw new IllegalArgumentException(id);
    }

    /**
     * Primeiro minuto, do início do incidente até 1 h depois do fim, em que a regra dispara
     * num disparo que não começou por causa do deploy das 14h (esticar o alarme do deploy não conta como detecção).
     */
    static int detect(Rules.Rule r, Burn with, Burn without, Timeline.Incident i) {
        for (int m = i.start(); m < Math.min(Timeline.N, i.end() + 60); m++) {
            if (!r.fires(with, m) || r.fires(without, m)) continue;
            int s = m;
            while (s > 0 && r.fires(with, s - 1)) s--;
            if (!r.fires(without, s)) return m;
        }
        return -1;
    }

    // ------------------------------------------------------------------ 6
    static void scenario6_lowTraffic() {
        title("Cenário 6 — Tráfego baixo: 2 req/min e um único erro já é 10% da janela de 5 min");
        int n = Timeline.N, outage = 20 * Timeline.DAY + 600, outLen = 30;
        System.out.println("  premissas: 4 serviços parecidos, 2 req/min cada, 0,05% de erro sorteado (semente 95);");
        System.out.println("  queda total de 30 min no dia 21 às 10:00 em todos; regra de page multi-janela (14,4× e 6×)");
        Random rnd = new Random(95);
        double[][] req = new double[4][n], err = new double[4][n];
        for (int s = 0; s < 4; s++)
            for (int m = 0; m < n; m++) {
                boolean down = m >= outage && m < outage + outLen;
                for (int k = 0; k < 2; k++) {
                    req[s][m]++;
                    if (rnd.nextDouble() < 0.0005 || down) err[s][m]++;
                }
            }
        double[] gr = new double[n], ge = new double[n];
        double synth = 18;
        double[] sr = new double[n], se = new double[n];
        for (int m = 0; m < n; m++) {
            for (int s = 0; s < 4; s++) {
                gr[m] += req[s][m];
                ge[m] += err[s][m];
            }
            boolean down = m >= outage && m < outage + outLen;
            sr[m] = req[0][m] + synth;
            se[m] = err[0][m] + (down ? synth : 0);
        }
        int errs = 0;
        for (int m = 0; m < n; m++) if (m < outage || m >= outage + outLen) errs += (int) err[0][m];
        System.out.printf("  serviço 1: %,d requisições em 30 dias, %d erros fora da queda%n", (int) (2L * n), errs);
        Rules.MultiWindow min10 = new Rules.MultiWindow("mín. 10 erros", Rules.PAGE.pairs(), 10);
        Object[][] cases = {
                {"serviço sozinho, regra pura", req[0], err[0], Rules.PAGE},
                {"serviço sozinho, exige 10 erros na janela longa", req[0], err[0], min10},
                {"4 serviços agregados num SLO só", gr, ge, Rules.PAGE},
                {"serviço + 18 req/min sintéticas no caminho real", sr, se, Rules.PAGE}};
        System.out.println("  variante                                            pages falsos   queda detectada em");
        for (Object[] c : cases) {
            Burn b = new Burn((double[]) c[1], (double[]) c[2], 0.999);
            List<Rules.Episode> eps = Rules.episodes((Rules.Rule) c[3], b, n);
            int fp = 0, det = -1;
            for (Rules.Episode e : eps) {
                boolean hit = e.from() < outage + outLen + 60 && e.to() > outage;
                if (hit && det < 0) det = Math.max(e.from(), outage);
                if (!hit) fp++;
            }
            System.out.printf("  %-50s %12d   %s%n", c[0], fp, det < 0 ? "—" : dur(det - outage + 1));
        }
        System.out.println("  » Com pouco tráfego a taxa de erro vira ruído: exija um mínimo de eventos, agregue serviços ou gere tráfego sintético.");
    }

    // ------------------------------------------------------------------ 7
    static void scenario7_composite() {
        title("Cenário 7 — SLO composto: a cadeia em série multiplica, a redundância compensa");
        String[] names = {"gateway", "autenticação", "catálogo", "pedidos", "banco", "pagamento (externo)", "recomendações"};
        double[] av = {0.9995, 0.999, 0.999, 0.9995, 0.9995, 0.995, 0.99};
        for (int i = 0; i < names.length; i++)
            System.out.printf("  %-20s %s%n", names[i], pct(av[i], av[i] >= 0.999 ? 2 : 1));
        double all = Nines.serial(av);
        double noReco = Nines.serial(av[0], av[1], av[2], av[3], av[4], av[5]);
        double asyncPay = Nines.serial(av[0], av[1], av[2], av[3], av[4]);
        double cat2 = Nines.redundant(av[2], 2);
        double best = Nines.serial(av[0], av[1], cat2, av[3], av[4]);
        Object[][] rows = {
                {"tudo em série, inclusive recomendações", all},
                {"recomendações com fallback (fora do caminho)", noReco},
                {"+ pagamento assíncrono por fila", asyncPay},
                {"+ catálogo em 2 regiões independentes", best}};
        System.out.println();
        for (Object[] r : rows) {
            double a = (double) r[1];
            System.out.printf("  %-46s %8s  → %s de indisponibilidade em 30 dias%n", r[0], pct(a, 3), dur((1 - a) * 30 * 1440));
        }
        System.out.printf("  catálogo em 2 regiões: %s se as falhas forem independentes (raramente são)%n", pct(cat2, 4));
        System.out.println("  » Cinco dependências de 99,9–99,95% em série já dão 99,65%: o SLO do serviço fica abaixo do produto, ou a arquitetura muda.");
    }

    // ------------------------------------------------------------------ 8
    static void scenario8_sla() {
        title("Cenário 8 — SLI × SLO × SLA: 12 meses, SLO interno de 99,95% e SLA de 99,9% com crédito");
        int[] days = {31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
        double[] downMin = {4, 12, 38, 9, 51, 0, 22, 70, 15, 3, 480, 18};
        double bill = 100_000;
        int belowSlo = 0, belowSla = 0;
        double credits = 0;
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            double a = 1 - downMin[i] / (days[i] * 1440.0);
            double credit = a < 0.99 ? 0.25 : a < 0.999 ? 0.10 : 0;
            if (a < 0.9995) belowSlo++;
            if (a < 0.999) belowSla++;
            credits += credit * bill;
            rows.add(String.format("  mês %2d: %4.0f min fora → %s%s%s", i + 1, downMin[i], pct(a, 3),
                    a < 0.9995 ? " · abaixo do SLO" : "", credit > 0 ? String.format(" · SLA quebrado, crédito de %.0f%%", credit * 100) : ""));
        }
        rows.forEach(System.out::println);
        System.out.printf("  %d meses abaixo do SLO (o time age antes do cliente cobrar) · %d abaixo do SLA · créditos: US$ %,.0f de US$ %,.0f%n",
                belowSlo, belowSla, credits, 12 * bill);
        System.out.println("  » SLI é a medida, SLO é o alvo interno (mais apertado), SLA é o contrato com multa. A folga entre eles é o alarme.");
    }

    // ------------------------------------------------------------------ formatação
    static String pct(double x, int dec) {
        return String.format("%." + dec + "f%%", 100 * x);
    }

    /** Duração legível a partir de minutos. */
    static String dur(double min) {
        if (min < 1) return String.format("%.0f s", min * 60);
        if (min < 60) return min == Math.floor(min) ? String.format("%.0f min", min) : String.format("%.1f min", min);
        if (min < 1440) {
            int h = (int) (min / 60), mm = (int) Math.round(min - 60 * h);
            if (mm == 60) { h++; mm = 0; }
            return mm == 0 ? h + " h" : h + " h " + mm + " min";
        }
        return String.format("%.1f dias", min / 1440);
    }
}
