package systemdesign.traffic.taillatency;

import static systemdesign.common.Console.title;

import java.util.Locale;

/**
 * Demo de latência de cauda ("The Tail at Scale", Dean e Barroso, 2013) em 7 cenários.
 * Acompanhe a saída junto com docs/traffic/53-tail-latency.html.
 *
 * Modelo: 10 réplicas, cada uma com um worker e uma fila; serviço lognormal com mediana de 1 ms;
 * cada réplica pausa 30 ms a cada ~2 s (GC, compactação, vizinho barulhento). Tudo simulado.
 */
public class TailLatencyDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        double[] leaf = scenario1_oneServer();
        scenario2_fanout(leaf);
        double p95 = Stats.pct(leaf, 95);
        double[] hedgedLeaf = scenario3_hedge(p95);
        scenario4_tied(p95);
        scenario5_overload(p95);
        scenario6_goodEnough(leaf, hedgedLeaf);
        scenario7_coordinatedOmission();
    }

    static ServerPool.Config base() {
        return new ServerPool.Config();
    }

    /** A cauda de um servidor só: a média esconde, os percentis mostram. */
    static double[] scenario1_oneServer() {
        title("Cenário 1 — Um servidor: 200 mil requisições, 50% de ocupação, pausas de 30 ms a cada ~2 s");
        ServerPool.Result r = ServerPool.run(base());
        double[] l = r.latencies;
        System.out.printf("  média %.2f ms · p50 %.2f · p90 %.2f · p99 %.2f · p99,9 %.2f · máximo %.1f ms%n",
                Stats.mean(l), r.pct(50), r.pct(90), r.pct(99), r.pct(99.9), l[l.length - 1]);
        ServerPool.Config noPause = base();
        noPause.pauseEveryMs = 1e12;
        ServerPool.Result np = ServerPool.run(noPause);
        System.out.printf("  sem as pausas: média %.2f ms · p50 %.2f · p99 %.2f · p99,9 %.2f%n", Stats.mean(np.latencies), np.pct(50), np.pct(99), np.pct(99.9));
        long slow = java.util.Arrays.stream(l).filter(x -> x > 10).count();
        System.out.printf("  %.2f%% das requisições passam de 10 ms; o servidor fica pausado %.1f%% do tempo%n",
                100.0 * slow / l.length, 100 * 30 / 2030.0);
        System.out.printf("  » A pausa atinge pouca gente, mas define a cauda: o p99 é %.0f× a mediana; sem pausas, %.0f×.%n", r.pct(99) / r.pct(50), np.pct(99) / np.pct(50));
        return l;
    }

    /** Fan-out: a requisição espera a folha mais lenta. */
    static void scenario2_fanout(double[] leaf) {
        title("Cenário 2 — Fan-out: a requisição espera N folhas (20 mil requisições por N)");
        double leafP99 = Stats.pct(leaf, 99);
        System.out.printf("  p99 de uma folha = %.2f ms%n", leafP99);
        System.out.printf("  %6s %10s %10s %12s %22s %10s%n", "N", "p50", "p99", "p99,9", "com folha > p99 dela", "teoria");
        for (int n : new int[]{1, 10, 100, 1000}) {
            double[] f = Stats.fanout(leaf, n, n, 20_000, n);
            double hit = Stats.hitSlow(leaf, n, leafP99, 20_000, 100 + n);
            System.out.printf("  %6d %8.2f ms %8.2f ms %10.2f ms %21.1f%% %9.1f%%%n", n, Stats.pct(f, 50), Stats.pct(f, 99), Stats.pct(f, 99.9),
                    100 * hit, 100 * (1 - Math.pow(0.99, n)));
        }
        System.out.println("  » Com 100 folhas, 63% das requisições esbarram em pelo menos uma folha no p99 dela:");
        System.out.println("    o p99 de um servidor vira a MEDIANA do todo. Não dá para resolver cauda só com servidores mais rápidos.");
    }

    /** Hedged requests: uma segunda cópia depois de um atraso. */
    static double[] scenario3_hedge(double p95) {
        title("Cenário 3 — Hedged requests: se não respondeu em d, manda uma cópia para outra réplica");
        System.out.printf("  %-28s %8s %8s %9s %10s %10s%n", "", "p50", "p99", "p99,9", "cópias", "desperdício");
        ServerPool.Result b = ServerPool.run(base());
        print("sem hedge", b);
        double[] hedged = null;
        for (double p : new double[]{50, 90, 95, 99}) {
            ServerPool.Config c = base();
            c.policy = ServerPool.Policy.HEDGE;
            c.hedgeDelayMs = Stats.pct(b.latencies, p);
            ServerPool.Result r = ServerPool.run(c);
            print(String.format("hedge após o p%.0f (%.2f ms)", p, c.hedgeDelayMs), r);
            if (p == 95) hedged = r.latencies;
        }
        System.out.println("  cópias = % das requisições que ganharam uma 2ª cópia; desperdício = serviço gasto em cópias que perderam ÷ trabalho original");
        System.out.println("  » Esperar o p95 antes de duplicar: poucas requisições ganham cópia e o p99 cai para um terço.");
        System.out.println("    Duplicar no p50 dá o melhor p99, mas manda cópia para metade das requisições: é a carga que vai pesar no cenário 5.");
        return hedged;
    }

    /** Tied requests: as duas cópias se cancelam quando uma começa. */
    static void scenario4_tied(double p95) {
        title("Cenário 4 — Tied requests: manda para duas réplicas; a que começar primeiro cancela a outra");
        System.out.printf("  %-28s %8s %8s %9s %10s %10s%n", "", "p50", "p99", "p99,9", "cópias", "desperdício");
        print("sem cópia", ServerPool.run(base()));
        ServerPool.Config h = base();
        h.policy = ServerPool.Policy.HEDGE;
        h.hedgeDelayMs = p95;
        print("hedge após o p95", ServerPool.run(h));
        for (double d : new double[]{0.05, 1.0}) {
            ServerPool.Config t = base();
            t.policy = ServerPool.Policy.TIED;
            t.cancelDelayMs = d;
            print(String.format("tied, aviso em %.2f ms", d), ServerPool.run(t));
        }
        ServerPool.Config p = base();
        p.policy = ServerPool.Policy.P2C;
        print("P2C (exemplo 05)", ServerPool.run(p));
        System.out.println("  » O tied vai para a fila de duas réplicas e corta o p50 também: a requisição pega a fila mais curta.");
        System.out.println("    O trabalho dobrado só acontece quando as duas começam antes do aviso chegar.");
    }

    /** O perigo: hedging sob carga alta acrescenta trabalho justamente quando falta capacidade. */
    static void scenario5_overload(double p95) {
        title("Cenário 5 — Sob carga: o hedging pode virar uma retentativa em massa (hedge após 5 ms fixos)");
        System.out.printf("  %-9s %-28s %9s %8s %12s %14s%n", "carga", "", "p99", "cópias", "desperdício", "trabalho ÷ cap.");
        for (double u : new double[]{0.5, 0.8, 0.9, 0.95}) {
            for (String mode : new String[]{"sem cópia", "hedge, cancela a perdedora", "hedge, NÃO cancela", "hedge, orçamento de 5%", "tied"}) {
                ServerPool.Config c = base();
                c.utilization = u;
                c.requests = 150_000;
                if (mode.startsWith("hedge")) {
                    c.policy = ServerPool.Policy.HEDGE;
                    c.hedgeDelayMs = 5;
                    if (mode.contains("NÃO")) c.cancelLosers = false;
                    if (mode.contains("orçamento")) c.hedgeBudget = 0.05;
                }
                if (mode.equals("tied")) c.policy = ServerPool.Policy.TIED;
                ServerPool.Result r = ServerPool.run(c);
                System.out.printf("  %-9s %-28s %7.1f ms %7.1f%% %11.1f%% %13.1f%%%n", String.format("%.0f%%", u * 100), mode, r.pct(99), r.copiesPct(),
                        100 * r.extraLoad(), 100 * r.measuredUtilization);
            }
        }
        System.out.println("  trabalho ÷ cap. = serviço executado ÷ capacidade durante o teste; acima de 100%, a fila não para de crescer");
        System.out.println("  » Quanto mais carga, mais requisições passam de 5 ms e mais cópias saem, justamente quando falta folga.");
        System.out.println("    Sem cancelar a perdedora, cada cópia é trabalho a mais: perto do limite, o hedge empurra o servidor para além dele.");
        System.out.println("    Com atraso fixo, a 95% quase toda requisição passa de 5 ms: o hedge vira cópia de tudo e não ajuda.");
        System.out.println("    O orçamento (como o de retentativas do exemplo 08) limita o estrago, e também o ganho.");
        System.out.println("    O tied melhora com a carga: com filas longas, o aviso chega antes de a outra cópia começar.");
    }

    /** "Bom o suficiente": responder sem esperar os últimos shards. */
    static void scenario6_goodEnough(double[] leaf, double[] hedgedLeaf) {
        title("Cenário 6 — Fan-out de 100 shards: esperar todos × responder com quase todos");
        System.out.printf("  %-36s %10s %10s %16s%n", "", "p50", "p99", "dados na resposta");
        for (int need : new int[]{100, 99, 98, 95}) {
            double[] f = Stats.fanout(leaf, 100, need, 20_000, 7);
            System.out.printf("  %-36s %8.2f ms %8.2f ms %15d%%%n", need == 100 ? "esperar os 100" : "responder com " + need, Stats.pct(f, 50), Stats.pct(f, 99), need);
        }
        double[] h = Stats.fanout(hedgedLeaf, 100, 100, 20_000, 7);
        System.out.printf("  %-36s %8.2f ms %8.2f ms %15d%%%n", "esperar os 100, folhas com hedge p95", Stats.pct(h, 50), Stats.pct(h, 99), 100);
        System.out.println("  » Se a aplicação aceita uma resposta com 98% dos dados (uma busca, uma recomendação), o p99 cai quase pela metade.");
        System.out.println("    Quando todo shard importa (um pedido, uma soma exata), a saída é atacar a cauda das folhas (hedge, tied).");
    }

    /** Medir errado: o gerador de carga que espera a resposta esconde a pausa. */
    static void scenario7_coordinatedOmission() {
        title("Cenário 7 — Coordinated omission: o mesmo servidor, uma pausa de 1 s, dois jeitos de medir");
        CoordinatedOmission.Run closed = CoordinatedOmission.closedLoop(), open = CoordinatedOmission.openLoop();
        System.out.printf("  %-42s %8s %9s %9s %10s %10s%n", "", "amostras", "p50", "p99", "p99,9", "máximo");
        for (Object[] row : new Object[][]{{"laço fechado (manda depois da resposta)", closed}, {"taxa fixa, medido desde o horário planejado", open}}) {
            CoordinatedOmission.Run r = (CoordinatedOmission.Run) row[1];
            double[] l = r.latencies();
            System.out.printf("  %-42s %8d %7.2f ms %7.2f ms %8.1f ms %8.1f ms%n", row[0], r.samples(), Stats.pct(l, 50), Stats.pct(l, 99), Stats.pct(l, 99.9), l[l.length - 1]);
        }
        System.out.println("  » O laço fechado para de mandar durante a pausa: registra UMA requisição lenta e o p99 sai perfeito.");
        System.out.println("    Os usuários de verdade não esperam o servidor acordar para clicar. Meça a partir do horário planejado.");
    }

    private static void print(String label, ServerPool.Result r) {
        System.out.printf("  %-28s %6.2f ms %6.2f ms %7.2f ms %9.1f%% %10.1f%%%n", label, r.pct(50), r.pct(99), r.pct(99.9),
                r.copiesPct(), 100 * r.extraLoad());
    }
}
