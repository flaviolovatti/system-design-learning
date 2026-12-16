package systemdesign.messaging.priorityqueue;

import static systemdesign.common.Console.title;

import systemdesign.messaging.priorityqueue.Simulator.Result;
import systemdesign.messaging.priorityqueue.Simulator.Stats;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Demo de filas de prioridade em 8 cenários: prioridade estrita e starvation, pesos por contagem × por tempo,
 * aging, inversão de prioridade, admissão e descarte por classe, justiça entre tenants, prioridade no broker
 * com prefetch e heap × buckets. Simulação em passos de 1 ms com relógio simulado e gerador com semente fixa:
 * a saída é a mesma em toda execução. Acompanhe com docs/messaging/83-priority-queues.html.
 */
public class PriorityQueueDemo {

    static final long H = 120_000;    // 2 minutos simulados
    static final int SEED = 83;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_strict();
        scenario2_weights();
        scenario3_aging();
        scenario4_inversion();
        scenario5_admission();
        scenario6_tenants();
        scenario7_broker();
        scenario8_structures();
    }

    static String n(long v) {
        return String.format("%,d", v);
    }

    static String ms(long v) {
        return n(v) + " ms";
    }

    static String pct(double v) {
        return String.format("%.1f%%", v * 100);
    }

    static Flow[] two(double altaLoad, int altaMs, double baixaLoad, int baixaMs) {
        return new Flow[]{
                Flow.ofLoad("alta", 0, 0, altaLoad, altaMs),
                Flow.ofLoad("baixa", 1, 0, baixaLoad, baixaMs)};
    }

    static void header() {
        System.out.printf("  %-26s %10s %10s %10s %12s %9s %8s%n",
                "política", "alta p99", "alta máx", "baixa p99", "baixa pior", "baixa fila", "baixa %");
    }

    static void row(Scheduler s, Result r) {
        Stats a = r.get("alta"), b = r.get("baixa");
        System.out.printf("  %-26s %10s %10s %10s %12s %9s %8s%n", s.name(),
                ms(a.pct(99)), ms(a.max()), ms(b.pct(99)), ms(b.worst()), n(b.pending), pct(r.share("baixa", 1)));
    }

    // ------------------------------------------------------------------------------------------------

    static void scenario1_strict() {
        title("Cenário 1 — Prioridade estrita: a alta voa, a baixa espera o que sobrar");
        System.out.println("  1 worker, 10 ms por mensagem, 2 minutos simulados. Carga = fração do worker que a classe pede.");
        double[][] cases = {{0.5, 0.3}, {0.85, 0.1}, {0.9, 0.3}};
        for (double[] c : cases) {
            Flow[] f = two(c[0], 10, c[1], 10);
            System.out.printf("%n  alta %.0f%% + baixa %.0f%% = %.0f%% do worker%n", f[0].load() * 100, f[1].load() * 100,
                    (f[0].load() + f[1].load()) * 100);
            header();
            for (Scheduler s : new Scheduler[]{new Fifo(), new StrictPriority(2)}) {
                row(s, Simulator.run(f, s, H, SEED, 1));
            }
        }
        System.out.println();
        System.out.println("  Com folga (80%), a estrita só troca espera da alta por espera da baixa, e as duas ficam bem.");
        System.out.println("  Com a alta em 85%, a baixa vive da sobra de 15%: espera média baixa, mas cauda longa (rajadas da alta).");
        System.out.println("  Acima de 100%, a FIFO atrasa todo mundo igual; a estrita protege a alta e a baixa passa fome:");
        System.out.println("  só recebe os 10% que a alta não usa, e a fila dela cresce sem parar (starvation).");
    }

    static void scenario2_weights() {
        title("Cenário 2 — Pesos: contar mensagens × contar tempo de worker");
        System.out.println("  alta: 10 ms por mensagem; baixa: 40 ms (relatório, reprocessamento). Peso desejado: 80% alta, 20% baixa.");
        double[][] cases = {{0.6, 0.3}, {0.8, 0.4}};
        for (double[] c : cases) {
            Flow[] f = two(c[0], 10, c[1], 40);
            System.out.printf("%n  alta %.0f%% + baixa %.0f%% = %.0f%% do worker%n", f[0].load() * 100, f[1].load() * 100,
                    (f[0].load() + f[1].load()) * 100);
            header();
            for (Scheduler s : new Scheduler[]{new StrictPriority(2), Drr.wrrByCount(4, 1), Drr.drrByTime(40, 10)}) {
                Result r = Simulator.run(f, s, H, SEED, 1);
                row(s, r);
            }
        }
        System.out.println();
        System.out.println("  4:1 por contagem parece 80/20, mas 4 × 10 ms contra 1 × 40 ms é 50/50 de tempo de worker:");
        System.out.println("  na sobrecarga a baixa leva até 50% e a fila da alta explode. DRR com quantum em ms divide o tempo,");
        System.out.println("  não as mensagens: a baixa recebe no máximo 20% e no mínimo 20% quando tem trabalho.");
    }

    static void scenario3_aging() {
        title("Cenário 3 — Aging: quem espera demais sobe de prioridade");
        System.out.println("  Prioridade efetiva = vantagem da classe + tempo esperado. Com aging de X ms, a baixa que esperou");
        System.out.println("  X ms a mais que a alta da frente passa na frente dela (é EDF com prazo = chegada + X).");
        double[][] cases = {{0.85, 0.1}, {0.9, 0.3}};
        for (double[] c : cases) {
            Flow[] f = two(c[0], 10, c[1], 10);
            System.out.printf("%n  alta %.0f%% + baixa %.0f%% = %.0f%% do worker%n", f[0].load() * 100, f[1].load() * 100,
                    (f[0].load() + f[1].load()) * 100);
            header();
            for (Scheduler s : new Scheduler[]{new StrictPriority(2), new Aging(2, 2000), new Aging(2, 500),
                    new Aging(2, 100), new Fifo()}) {
                row(s, Simulator.run(f, s, H, SEED, 1));
            }
        }
        System.out.println();
        System.out.println("  Com folga, o aging corta a cauda da baixa e cobra da alta: quanto menor o X, mais perto da FIFO.");
        System.out.println("  Na sobrecarga ele não cria capacidade e vira quase FIFO: a baixa da frente já esperou mais que X,");
        System.out.println("  passa na frente, e a alta também espera ~19 s. Aging resolve fome com folga; sobrecarga pede");
        System.out.println("  admissão e descarte (cenário 5).");
    }

    static void scenario4_inversion() {
        title("Cenário 4 — Inversão de prioridade: a alta espera a média por causa de um lock da baixa");
        for (boolean inh : new boolean[]{false, true}) {
            List<InversionModel.Task> ts = new java.util.ArrayList<>();
            ts.add(new InversionModel.Task("baixa (segura o lock, 10 ms)", 2, 0, 10, true));
            ts.add(new InversionModel.Task("alta (precisa do lock, 5 ms)", 0, 2, 5, true));
            for (int i = 0; i < 20; i++) {
                ts.add(new InversionModel.Task("média " + (i + 1), 1, 3 + i, 10, false));
            }
            Map<String, Long> fin = InversionModel.run(ts, inh);
            System.out.printf("%n  %s%n", inh ? "com herança de prioridade:" : "sem herança:");
            System.out.printf("    baixa termina em t=%s; alta (chegou em t=2) termina em t=%s, %s depois de chegar;%n",
                    ms(fin.get("baixa (segura o lock, 10 ms)")), ms(fin.get("alta (precisa do lock, 5 ms)")),
                    ms(fin.get("alta (precisa do lock, 5 ms)") - 2));
            System.out.printf("    as 20 médias (10 ms cada, sem lock) terminam em t=%s.%n", ms(fin.get("média 20")));
        }
        System.out.println();
        System.out.println("  Sem herança, a média preempta a baixa, a baixa não solta o lock e a alta espera as 200 ms das médias.");
        System.out.println("  Com herança, a baixa roda como alta enquanto alguém alto espera o lock dela: termina, solta, a alta entra.");
        System.out.println("  Em filas, o mesmo desenho aparece quando uma mensagem alta depende de algo que uma baixa segura:");
        System.out.println("  um lock de linha, a única conexão livre do pool, um worker ocupado com um lote longo.");
    }

    static void scenario5_admission() {
        title("Cenário 5 — Sobrecarga: quem entra na fila e quem é descartado");
        Flow[] f = two(0.9, 10, 0.6, 10);
        System.out.printf("  alta 90%% + baixa 60%% = 150%% do worker; buffer de 200 mensagens; 2 minutos.%n%n");
        System.out.printf("  %-30s %8s %10s %10s %10s %10s %10s%n", "admissão", "alta serv", "alta recus", "alta p99",
                "baixa serv", "baixa recus", "expulsas");
        Scheduler[] ss = {
                new Bounded(new Fifo(), "FIFO, limite 200", 200),
                new Bounded(new StrictPriority(2), "estrita, limite 200 total", 200),
                new Bounded(new StrictPriority(2), "estrita, limite 150 + 50", 150, 50),
                new PushOut(2, 200)};
        for (Scheduler s : ss) {
            Result r = Simulator.run(f, s, H, SEED, 1);
            Stats a = r.get("alta"), b = r.get("baixa");
            System.out.printf("  %-30s %8s %10s %10s %10s %10s %10s%n", s.name(), n(a.served), n(a.rejected),
                    ms(a.pct(99)), n(b.served), n(b.rejected), n(b.evicted));
        }
        System.out.println();
        System.out.println("  FIFO com limite: recusa alta e baixa na mesma proporção, e toda mensagem aceita espera o buffer inteiro.");
        System.out.println("  Estrita com limite total: a alta aceita sai rápido, mas a baixa, que quase não sai, mantém o buffer");
        System.out.println("  cheio, e a alta é recusada exatamente tanto quanto na FIFO. Prioridade na saída não protege a entrada.");
        System.out.println("  Reserva por classe ou expulsão da baixa zeram as recusas da alta.");
        System.out.println("  (servidas = retiradas da fila em 2 minutos; as que ficaram no buffer no fim não entram na conta)");
    }

    static void scenario6_tenants() {
        title("Cenário 6 — Mesma prioridade, tenants diferentes: um cliente barulhento");
        Flow[] f = {
                Flow.ofLoad("tenant A", 0, 0, 1.0, 10),
                Flow.ofLoad("tenant B", 0, 1, 0.05, 10),
                Flow.ofLoad("tenant C", 0, 2, 0.05, 10),
                Flow.ofLoad("tenant D", 0, 3, 0.05, 10)};
        System.out.println("  Tudo na mesma classe. A manda 100% da capacidade sozinho (importação em massa); B, C e D, 5% cada.");
        for (Scheduler s : new Scheduler[]{new Fifo(), Drr.fairByTenant(4, 10)}) {
            Result r = Simulator.run(f, s, H, SEED, 1);
            System.out.printf("%n  %s%n", s.name());
            System.out.printf("  %-10s %10s %10s %12s %9s %8s%n", "tenant", "servidas", "p99", "pior", "na fila", "worker");
            for (Stats x : r.flows) {
                System.out.printf("  %-10s %10s %10s %12s %9s %8s%n", x.name, n(x.served), ms(x.pct(99)), ms(x.worst()),
                        n(x.pending), pct(r.share(x.name, 1)));
            }
        }
        System.out.println();
        System.out.println("  Na FIFO, o excesso de A vira fila para todo mundo. No rodízio por tenant, B, C e D esperam no máximo");
        System.out.println("  uma volta, e a fila que cresce é só a de A, que é quem pediu mais do que cabe.");
    }

    static void scenario7_broker() {
        title("Cenário 7 — Prioridade no broker × prefetch do consumidor");
        System.out.println("  500 mensagens baixas na fila em t=0; 1 consumidor, 10 ms cada; uma mensagem alta chega em t=1.005 ms.");
        System.out.println();
        System.out.println("  fila com prioridade no broker (estilo x-max-priority):");
        for (int p : new int[]{1, 10, 100, 0}) {
            long w = PrefetchModel.brokerPriority(500, 1005, 10, p);
            System.out.printf("    prefetch %-10s → a alta espera %s%n", p == 0 ? "ilimitado" : n(p), ms(w));
        }
        System.out.println("  duas filas, consumidor consulta a alta antes (estilo SQS, Kafka com tópicos separados):");
        for (int b : new int[]{1, 10, 100}) {
            long w = PrefetchModel.twoQueues(500, 1005, 10, b);
            System.out.printf("    lote de %-10s → a alta espera %s%n", n(b), ms(w));
        }
        System.out.println();
        System.out.println("  O broker só ordena o que ainda não entregou. O que está no buffer do consumidor é FIFO, então a espera");
        System.out.println("  da alta é ~ prefetch × tempo de serviço. Com duas filas, a alta espera o fim do lote em andamento.");
        System.out.println("  Nos dois casos, prioridade exige prefetch e lote pequenos.");
    }

    static void scenario8_structures() {
        title("Cenário 8 — Heap × buckets: custo por operação e ordem dentro do nível");
        int levels = 10, fill = 10_000, ops = 100_000;
        System.out.printf("  %s níveis, fila com %s mensagens, %s inserções + %s retiradas.%n%n", levels, n(fill), n(ops), n(ops));
        System.out.printf("  %-26s %14s %10s %22s%n", "estrutura", "trabalho", "por op", "fora de ordem no nível");
        for (HeapVsBuckets.Report r : new HeapVsBuckets.Report[]{
                HeapVsBuckets.heap(false, levels, fill, ops, SEED),
                HeapVsBuckets.heap(true, levels, fill, ops, SEED),
                HeapVsBuckets.buckets(levels, fill, ops, SEED)}) {
            System.out.printf("  %-26s %14s %10s %22s%n", r.name(), n(r.work()), String.format("%.2f", r.perOp()),
                    n(r.outOfOrder()));
        }
        System.out.println("  (trabalho: comparações no heap; acessos a filas nos buckets)");
        System.out.println();
        System.out.println("  O heap não é estável: comparando só a prioridade, mensagens do mesmo nível saem fora da ordem de");
        System.out.println("  chegada. Desempatar por número de sequência resolve, ao custo de mais comparações. Com poucos níveis,");
        System.out.println("  um vetor de filas FIFO é O(níveis) no pior caso, FIFO por construção e o que os brokers fazem.");
    }
}
