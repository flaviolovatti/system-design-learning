package systemdesign.resilience.backpressure;

import static systemdesign.common.Console.title;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Demo de backpressure e load shedding em 6 cenários.
 * Acompanhe a saída junto com docs/resilience/32-backpressure-load-shedding.html.
 *
 * O servidor: 4 workers, 10 ms por requisição em média → capacidade de 400 requisições/s.
 * O cliente desiste depois de 500 ms.
 */
public class BackpressureDemo {

    static final double CAPACITY = 400;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_loadSweep();
        scenario2_little();
        scenario3_priority();
        scenario4_metastable();
        scenario5_pipeline();
        scenario6_adaptiveLimit();
    }

    static final List<Supplier<QueuePolicy>> POLICIES = List.of(
            QueuePolicy.Unbounded::new,
            QueuePolicy.DeadlineAware::new,
            () -> new QueuePolicy.Bounded(40),
            () -> new QueuePolicy.CoDelLifo(300, 100, 50, 1000));

    /** De 50% a 200% da capacidade, com cada política de fila. */
    static void scenario1_loadSweep() {
        title("Cenário 1 — Carga de 50% a 200% da capacidade (400/s), 50 s medidos depois de 10 s de aquecimento");
        double[] loads = {0.5, 0.8, 0.95, 1.1, 1.5, 2.0};
        for (Supplier<QueuePolicy> p : POLICIES) {
            System.out.printf("  %s%n", p.get().name());
            System.out.printf("    %6s %10s %12s %10s %10s %12s %14s%n", "carga", "goodput/s", "throughput/s", "p50", "p99", "recusadas", "CPU à toa");
            for (double load : loads) {
                OverloadSim.Stats s = OverloadSim.run(new OverloadSim.Config().rate(load * CAPACITY).policy(p));
                System.out.printf("    %5.0f%% %10.0f %12.0f %10s %10s %11.1f%% %13.1f%%%n", load * 100, s.goodput(), s.throughput(),
                        ms(s.p50()), ms(s.p99()), s.refusedPct(), s.wastedPct());
            }
        }
        System.out.println("  goodput = respostas que chegaram ao cliente em até 500 ms · CPU à toa = tempo gasto em respostas que ninguém leu");
        System.out.println("  » Fila ilimitada a 110%: o servidor trabalha a 100% e entrega quase nada a tempo (congestion collapse).");
        System.out.println("  » Descartar quem já desistiu ajuda, mas não basta: quem sai da fila perto do fim do prazo ainda termina atrasado.");
        System.out.println("  » Recusar cedo (fila limitada) mantém o goodput na capacidade e a latência limitada. CoDel troca um pouco de goodput por p99 menor.");
    }

    /** L = λ·W, e como usar isso para dimensionar a fila. */
    static void scenario2_little() {
        title("Cenário 2 — Lei de Little: L = λ · W (fila ilimitada a 80% da capacidade)");
        OverloadSim.Stats s = OverloadSim.run(new OverloadSim.Config().rate(0.8 * CAPACITY));
        double lambda = s.throughput();
        double w = s.okLatency.stream().mapToDouble(Double::doubleValue).average().orElse(0) / 1000;
        double l = s.inSystemArea / s.measureMs;
        System.out.printf("  medido: λ = %.1f requisições/s · W = %.2f ms no sistema · L = %.2f requisições no sistema em média%n", lambda, w * 1000, l);
        System.out.printf("  λ · W = %.2f  (bate com L = %.2f)%n", lambda * w, l);
        System.out.println();
        System.out.println("  dimensionando: espera máxima aceitável na fila de 100 ms × vazão de 400/s = fila de 40");
        for (int limit : new int[]{10, 40, 400}) {
            OverloadSim.Stats b = OverloadSim.run(new OverloadSim.Config().rate(1.5 * CAPACITY).policy(() -> new QueuePolicy.Bounded(limit)));
            System.out.printf("    fila %3d a 150%%: espera na fila p99 = %7s · resposta p99 = %7s · recusadas %4.1f%% · goodput %3.0f/s%n",
                    limit, ms(b.percentile(b.sojourn, 0.99)), ms(b.p99()), b.refusedPct(), b.goodput());
        }
        System.out.println("  » A fila não aumenta a capacidade: só decide quanto tempo cada um espera antes de ser atendido ou recusado.");
        System.out.println();
        System.out.println("  e se o servidor ficar 2,5x mais lento (25 ms por requisição, capacidade 160/s), com 150% dessa capacidade?");
        for (Supplier<QueuePolicy> p : List.<Supplier<QueuePolicy>>of(() -> new QueuePolicy.Bounded(40), () -> new QueuePolicy.CoDelLifo(300, 100, 50, 1000))) {
            OverloadSim.Config c = new OverloadSim.Config().rate(1.5 * 160).policy(p);
            c.meanServiceMs = 25;
            OverloadSim.Stats b = OverloadSim.run(c);
            System.out.printf("    %-14s espera na fila p99 = %7s · resposta p99 = %7s · goodput %3.0f/s%n", p.get().name(), ms(b.percentile(b.sojourn, 0.99)), ms(b.p99()), b.goodput());
        }
        System.out.println("  » A fila de 40 foi dimensionada para 400/s: com o servidor lento, 40 na fila viram ~250 ms de espera em média (359 ms no p99).");
        System.out.println("    CoDel mede TEMPO na fila, não tamanho, e por isso se ajusta sozinho à velocidade do servidor.");
    }

    /** Sob sobrecarga, sobrevive o que importa. */
    static void scenario3_priority() {
        title("Cenário 3 — Descarte por criticidade a 150%: 20% das requisições são \"finalizar compra\", 80% \"recomendações\"");
        System.out.printf("  %-26s %22s %22s %10s%n", "", "finalizar compra a tempo", "recomendações a tempo", "goodput/s");
        for (Supplier<QueuePolicy> p : List.<Supplier<QueuePolicy>>of(() -> new QueuePolicy.Bounded(40), () -> new QueuePolicy.ByPriority(40))) {
            OverloadSim.Config c = new OverloadSim.Config().rate(1.5 * CAPACITY).policy(p);
            c.criticalShare = 0.2;
            OverloadSim.Stats s = OverloadSim.run(c);
            System.out.printf("  %-26s %21.1f%% %21.1f%% %10.0f%n", p.get().name(), 100.0 * s.criticalOk / s.criticalOffered,
                    100.0 * s.bestOk / s.bestOffered, s.goodput());
        }
        System.out.println("  » O total atendido é o mesmo: a capacidade não mudou. O que muda é QUEM fica de fora.");
    }

    /** Um pico curto, e retentativas que mantêm o sistema caído depois que o pico passou. */
    static void scenario4_metastable() {
        title("Cenário 4 — Falha metaestável: 90% de carga, pico de 200% por 5 s (t=20 a 25 s), 180 s simulados; clientes repetem após o timeout");
        System.out.printf("  %-38s %10s %10s %10s %12s %12s%n", "", "10-20 s", "20-25 s", "40-60 s", "160-180 s", "CPU à toa");
        record Case(String name, Supplier<QueuePolicy> p, int retries, boolean budget) {
        }
        List<Case> cases = List.of(
                new Case("fila ilimitada, sem retentativa", QueuePolicy.Unbounded::new, 0, false),
                new Case("fila ilimitada, 2 retentativas", QueuePolicy.Unbounded::new, 2, false),
                new Case("fila ilimitada, 2 retent. + orçamento", QueuePolicy.Unbounded::new, 2, true),
                new Case("ilimitada + deadline, 2 retentativas", QueuePolicy.DeadlineAware::new, 2, false),
                new Case("limitada (40), 2 retentativas", () -> new QueuePolicy.Bounded(40), 2, false));
        for (Case k : cases) {
            OverloadSim.Config c = new OverloadSim.Config().rate(0.9 * CAPACITY).policy(k.p());
            c.warmupMs = 0;
            c.durationMs = 180_000;
            c.spikeFromMs = 20_000;
            c.spikeToMs = 25_000;
            c.spikeRate = 2.0 * CAPACITY;
            c.retryOnTimeout = k.retries() > 0;
            c.maxRetries = k.retries();
            c.retryBudget = k.budget();
            OverloadSim.Stats s = OverloadSim.run(c);
            System.out.printf("  %-38s %8.0f/s %8.0f/s %8.0f/s %10.0f/s %11.1f%%%n", k.name(), s.goodputBetween(10_000, 20_000),
                    s.goodputBetween(20_000, 25_000), s.goodputBetween(40_000, 60_000), s.goodputBetween(160_000, 180_000), s.wastedPct());
        }
        System.out.println("  goodput em cada janela; depois do pico a carga nova volta a 90% (360/s)");
        System.out.println("  » Sem retentativas, o pico deixa ~2.000 requisições na fila, que drenam a 40/s: o sistema volta sozinho perto de t=70 s.");
        System.out.println("  » Com retentativas cegas, cada timeout vira uma requisição nova e a antiga continua na fila: nunca mais volta.");
        System.out.println("    O orçamento de 10% não salva: a fila já está tão grande que drenaria a 4/s. O gatilho foi o pico; o que mantém o sistema caído são as retentativas.");
        System.out.println("  » Descartar o vencido ajuda pouco. Recusar cedo (fila limitada) nem deixa o sistema cair, nem durante o pico.");
    }

    /** Produtor rápido e consumidor lento: empurrar, descartar ou pedir. */
    static void scenario5_pipeline() {
        title("Cenário 5 — Backpressure explícito: produtor de 1.000/s, consumidor de 400/s");
        System.out.printf("  %-28s %6s %12s %12s %14s %14s%n", "", "t", "no buffer", "descartadas", "na origem", "idade ao sair");
        for (Pipeline.Mode m : Pipeline.Mode.values()) {
            String label = switch (m) {
                case PUSH_UNBOUNDED -> "push, buffer ilimitado";
                case PUSH_DROP -> "push, buffer de 1.000";
                case PULL -> "pull (request(n)), 1.000";
            };
            for (Pipeline.Snapshot s : Pipeline.run(m, 1000, 60, 10, 30, 60)) {
                System.out.printf("  %-28s %4.0f s %12s %12s %14s %11.0f ms%n", label, s.t(), fmt(s.buffer()), fmt(s.dropped()), fmt(s.waitingAtSource()), s.ageMs());
                label = "";
            }
        }
        System.out.println("  » Push sem limite: memória e latência crescem sem parar até o processo morrer.");
        System.out.println("  » Push com limite: memória fixa, mas 58% das mensagens se perdem.");
        System.out.println("  » Pull: o produtor desacelera para 400/s e nada se perde; o atraso fica na origem, que precisa conseguir esperar.");
    }

    /** O limite de concorrência que se ajusta sozinho quando a dependência fica lenta. */
    static void scenario6_adaptiveLimit() {
        title("Cenário 6 — Limite de concorrência no cliente: 300 req/s; aos 30 s o servidor fica 2,5x mais lento (400/s → 160/s)");
        System.out.printf("  %-18s %-20s %10s %10s %12s %12s %12s%n", "limite", "fase", "goodput/s", "p99", "recusadas", "limite médio", "em voo");
        record Case(String name, boolean adaptive, double start) {
        }
        for (Case k : List.of(new Case("fixo em 100", false, 100), new Case("fixo em 8", false, 8), new Case("AIMD (alvo 50 ms)", true, 20))) {
            String label = k.name();
            for (AdaptiveLimit.Phase p : AdaptiveLimit.run(k.adaptive(), k.start(), 300)) {
                System.out.printf("  %-18s %-20s %10.0f %8.0f ms %11.1f%% %12.1f %12.1f%n", label, p.name(), p.goodput(), p.p99(), p.rejectedPct(), p.avgLimit(), p.avgInFlight());
                label = "";
            }
        }
        System.out.println("  » Limite alto demais: na fase lenta, as requisições esperam em fila dentro do servidor e estouram o timeout.");
        System.out.println("  » Limite baixo demais: recusa trabalho que o servidor daria conta na fase normal.");
        System.out.println("  » AIMD acha o ponto sozinho, medindo a latência: sobe devagar enquanto está rápido, corta 10% quando fica lento.");
    }

    static String ms(double v) {
        return Double.isNaN(v) ? "—" : String.format("%.0f ms", v);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
