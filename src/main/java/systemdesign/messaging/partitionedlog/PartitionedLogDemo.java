package systemdesign.messaging.partitionedlog;

import static systemdesign.common.Console.title;

import systemdesign.messaging.partitionedlog.ConsumerGroup.CommitPolicy;
import systemdesign.messaging.partitionedlog.ConsumerGroup.RebalanceMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo do log particionado (estilo Kafka) em 6 cenários.
 * Acompanhe a saída junto com docs/messaging/22-partitioned-log.html.
 */
public class PartitionedLogDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_orderByKey();
        scenario2_parallelism();
        scenario3_crashAndCommit();
        scenario4_hotKey();
        scenario5_independentGroups();
        scenario6_retentionAndCompaction();
    }

    /** A ordem só existe dentro de uma partição: com chave, os eventos de um pedido ficam juntos. */
    static void scenario1_orderByKey() {
        title("Cenário 1 — Ordem: 300 pedidos × (criado, pago, enviado), 3 partições, 3 consumidores");
        for (boolean keyed : new boolean[]{true, false}) {
            Topic t = new Topic("pedidos", 3);
            for (int block = 0; block < 300; block += 10) {
                for (String ev : List.of("criado", "pago", "enviado")) {
                    for (int i = block; i < block + 10; i++) {
                        String key = "pedido-" + i;
                        Record r = t.partitions.get(keyed ? t.partitionFor(key) : t.partitionFor(null)).append(keyed ? key : null, key + ":" + ev, 0);
                        if (keyed && i < 3 && ev.equals("criado")) System.out.printf("  %s → partição %d%n", key, r.partition());
                    }
                }
            }
            ConsumerGroup g = new ConsumerGroup("rastreio", t, CommitPolicy.AFTER_PROCESSING, RebalanceMode.EAGER, 1);
            g.minProcessMs = 1;
            g.maxProcessMs = 9;
            g.batchSize = 10;
            g.rebalanceMs = 0;
            for (String c : List.of("c1", "c2", "c3")) g.join(c);
            // registra a ordem por pedido (com ou sem chave no registro)
            g.trackOrder = true;
            g.runUntilDrained(600_000);
            int outOfOrder = 0;
            java.util.Map<String, List<String>> byOrder = new java.util.HashMap<>();
            for (List<String> vals : g.processedOrderByKey.values()) {
                for (String v : vals) byOrder.computeIfAbsent(v.substring(0, v.indexOf(':')), k -> new ArrayList<>()).add(v.substring(v.indexOf(':') + 1));
            }
            for (List<String> evs : byOrder.values()) if (!evs.equals(List.of("criado", "pago", "enviado"))) outOfOrder++;
            System.out.printf("  %-34s %3d de 300 pedidos processados fora de ordem%n", keyed ? "com chave (pedido-N):" : "sem chave (round-robin):", outOfOrder);
        }
        System.out.println("  » Com chave, os 3 eventos de um pedido vão para a mesma partição e um único consumidor os lê em ordem.");
        System.out.println("  » Sem chave, cada evento cai numa partição; consumidores em velocidades diferentes processam \"enviado\" antes de \"pago\".");
    }

    /** Cada partição tem um único dono no grupo: o paralelismo para no número de partições. */
    static void scenario2_parallelism() {
        title("Cenário 2 — Paralelismo: 6 partições, 4.500 registros/s, cada consumidor processa 1.000/s, 30 s");
        System.out.printf("  %-14s %-34s %16s %14s %10s%n", "consumidores", "partições de cada um", "processados/s", "lag no fim", "ociosos");
        for (int k : new int[]{1, 2, 3, 4, 5, 6, 8}) {
            Topic t = new Topic("eventos", 6);
            Random rnd = new Random(5);
            ConsumerGroup g = new ConsumerGroup("app", t, CommitPolicy.AFTER_PROCESSING, RebalanceMode.EAGER, 2);
            g.rebalanceMs = 0;
            g.producer = (now, topic) -> {
                int n = 4 + (now % 2 == 0 ? 1 : 0);
                for (int i = 0; i < n; i++) topic.produce("user-" + rnd.nextInt(10_000), "v", now);
            };
            for (int i = 1; i <= k; i++) g.join("c" + i);
            g.runUntil(30_000);
            long processed = g.members.values().stream().mapToLong(m -> m.processed).sum();
            long idle = g.members.values().stream().filter(m -> m.partitions.isEmpty()).count();
            StringBuilder parts = new StringBuilder();
            for (ConsumerGroup.Member m : g.members.values()) parts.append(m.partitions.size()).append(" ");
            System.out.printf("  %-14d %-34s %16s %14s %10d%n", k, parts.toString().trim(), fmt(processed / 30), fmt(g.lagTotal()), idle);
        }
        System.out.println("  » Até 6 consumidores, cada um a mais aumenta a vazão. O 7º e o 8º não recebem partição nenhuma: ficam ociosos.");
        System.out.println("  » Com 4 ou 5, a divisão é desigual (2+2+1+1): quem tem 2 partições recebe 1.500/s e não dá conta.");
    }

    /** Um consumidor cai no meio de um lote: o que acontece com o que ele já tinha buscado? */
    static void scenario3_crashAndCommit() {
        title("Cenário 3 — Crash de c2 em t=1.130 ms (6 partições × 200 registros, lotes de 50, 5 ms por registro)");
        System.out.printf("  %-44s %12s %14s %14s %18s%n", "", "duplicados", "nunca vistos", "terminou em", "c1+c3 parados");
        List<String> timeline = null;
        for (RebalanceMode mode : RebalanceMode.values()) {
            for (CommitPolicy policy : CommitPolicy.values()) {
                Topic t = new Topic("pedidos", 6);
                for (int i = 0; i < 1200; i++) t.partitions.get(i % 6).append("pedido-" + i, "v", 0);
                ConsumerGroup g = new ConsumerGroup("faturamento", t, policy, mode, 3);
                g.minProcessMs = g.maxProcessMs = 5;
                g.batchSize = 50;
                for (String c : List.of("c1", "c2", "c3")) g.join(c);
                g.runUntil(1_130);
                long pausedBefore = g.members.values().stream().filter(m -> !m.id.equals("c2")).mapToLong(m -> m.pausedMs).sum();
                g.crash("c2");
                long end = g.runUntilDrained(600_000);
                long paused = g.members.values().stream().filter(m -> m.alive).mapToLong(m -> m.pausedMs).sum() - pausedBefore;
                String label = (policy == CommitPolicy.AFTER_PROCESSING ? "commit DEPOIS de processar" : "commit ANTES de processar") + " · " + (mode == RebalanceMode.EAGER ? "eager" : "cooperative");
                System.out.printf("  %-44s %12s %14s %11.1f s %15s ms%n", label, fmt(g.duplicates()), fmt(g.neverProcessed()), end / 1000.0, fmt(paused));
                if (mode == RebalanceMode.EAGER && policy == CommitPolicy.AFTER_PROCESSING) timeline = g.events;
            }
        }
        System.out.println();
        System.out.println("  linha do tempo (commit depois · eager):");
        timeline.forEach(e -> System.out.println("    " + e));
        System.out.println("  » Commit DEPOIS: o que c2 processou depois do último commit é processado de novo (at-least-once): o consumidor precisa ser idempotente.");
        System.out.println("  » Commit ANTES: o resto do lote que c2 já tinha commitado nunca é processado (at-most-once).");
        System.out.println("  » Nos dois modos, as partições de c2 ficam sem ninguém do crash até o fim do rebalance (session timeout + rebalance = 3,5 s).");
        System.out.println("  » Eager para o grupo inteiro no rebalance; cooperative só para as partições que mudam de dono.");
    }

    /** Uma chave com 40% do tráfego: uma partição recebe muito mais que as outras. */
    static void scenario4_hotKey() {
        title("Cenário 4 — Chave quente: 5.000 registros/s, 40% da loja-mega, 6 partições e 6 consumidores (1.000/s cada), 60 s");
        for (boolean salted : new boolean[]{false, true}) {
            Topic t = new Topic("vendas", 6);
            Random rnd = new Random(9);
            ConsumerGroup g = new ConsumerGroup("estoque", t, CommitPolicy.AFTER_PROCESSING, RebalanceMode.EAGER, 4);
            g.rebalanceMs = 0;
            g.producer = (now, topic) -> {
                for (int i = 0; i < 5; i++) {
                    boolean hot = rnd.nextInt(100) < 40;
                    String key = hot ? (salted ? "loja-mega#" + rnd.nextInt(60) : "loja-mega") : "loja-" + rnd.nextInt(5_000);
                    topic.produce(key, "venda", now);
                }
            };
            for (int i = 1; i <= 6; i++) g.join("c" + i);
            g.runUntil(60_000);
            StringBuilder recv = new StringBuilder(), lag = new StringBuilder();
            for (int p = 0; p < 6; p++) {
                recv.append(String.format("%6s", fmt(t.partition(p).endOffset() / 60)));
                lag.append(String.format("%8s", fmt(g.lag(p))));
            }
            System.out.printf("  %s%n", salted ? "loja-mega com sufixo aleatório (loja-mega#0..59):" : "chave = loja (a loja-mega cai sempre na mesma partição):");
            System.out.printf("    recebido por partição (por s): %s%n", recv);
            System.out.printf("    lag por partição no fim:      %s   · total %s%n", lag, fmt(g.lagTotal()));
        }
        System.out.println("  » A capacidade total (6.000/s) sobra, mas uma partição recebe 2.500/s e só um consumidor pode lê-la: o lag cresce sem parar.");
        System.out.println("  » Espalhar a chave quente resolve a carga e perde a ordem entre as vendas da loja-mega. Às vezes a resposta é mudar a chave.");
    }

    /** O log não apaga ao ler: cada grupo tem o seu offset, e dá para voltar no tempo. */
    static void scenario5_independentGroups() {
        title("Cenário 5 — Vários grupos, cada um com o seu offset (1.000 pagamentos já gravados)");
        Topic t = new Topic("pagamentos", 3);
        for (int i = 0; i < 1000; i++) t.produce("cliente-" + (i % 97), "pagamento-" + i, 0);
        ConsumerGroup billing = runGroup(t, "cobranca", false);
        System.out.printf("  grupo cobranca (do começo):        processou %s%n", fmt(billing.processedTimes.size()));
        ConsumerGroup analytics = runGroup(t, "analytics", false);
        System.out.printf("  grupo analytics, criado DEPOIS, auto.offset.reset=earliest: processou %s (o histórico inteiro)%n", fmt(analytics.processedTimes.size()));
        ConsumerGroup notif = runGroup(t, "notificacoes", true);
        System.out.printf("  grupo notificacoes, criado depois, auto.offset.reset=latest: processou %s (só o que chegar daqui para frente)%n", fmt(notif.processedTimes.size()));
        for (int i = 1000; i < 1200; i++) t.produce("cliente-" + (i % 97), "pagamento-" + i, 0);
        for (ConsumerGroup g : List.of(billing, analytics, notif)) g.runUntilDrained(600_000);
        System.out.printf("  chegam 200 pagamentos novos → cobranca +%s · analytics +%s · notificacoes +%s%n",
                fmt(billing.processedTimes.size() - 1000), fmt(analytics.processedTimes.size() - 1000), fmt(notif.processedTimes.size()));
        // bug corrigido na cobrança: volta o offset 100 registros em cada partição e reprocessa
        ConsumerGroup replay = new ConsumerGroup("cobranca", t, CommitPolicy.AFTER_PROCESSING, RebalanceMode.EAGER, 7);
        replay.rebalanceMs = 0;
        for (int p = 0; p < 3; p++) replay.committed.put(p, t.partition(p).endOffset() - 100);
        replay.join("c1");
        replay.runUntilDrained(600_000);
        System.out.printf("  bug corrigido: a cobranca volta 100 offsets por partição (kafka-consumer-groups --reset-offsets) → reprocessa %s%n", fmt(replay.processedTimes.size()));
        System.out.println("  » Numa fila (exemplo 13), a mensagem some quando é confirmada: um consumidor novo não vê o passado, e reprocessar exige guardar cópia.");
        System.out.println("  » No log, ler não apaga. Cada grupo é só um conjunto de offsets: adicionar um leitor ou voltar no tempo não custa nada aos outros.");
    }

    /** O log não cresce para sempre: retenção apaga do começo; compaction guarda o último valor de cada chave. */
    static void scenario6_retentionAndCompaction() {
        title("Cenário 6 — Retenção e compaction");
        Partition p = new Partition(0);
        for (int i = 0; i < 1000; i++) p.append("k" + i, "v" + i, i);
        long committed = 200;   // o grupo "relatorio" parou aqui e ficou fora do ar
        long deleted = p.applyRetention(500);
        System.out.printf("  retenção (máx. 500 registros, apaga segmentos inteiros de %d): apagou %s · log agora vai de %d a %d%n",
                Partition.SEGMENT_RECORDS, fmt(deleted), p.startOffset(), p.endOffset() - 1);
        System.out.printf("  o grupo relatorio volta com offset %d < %d → OffsetOutOfRange%n", committed, p.startOffset());
        System.out.printf("    auto.offset.reset=earliest: recomeça em %d → %s registros (%d..%d) perdidos para ele%n", p.startOffset(), fmt(p.startOffset() - committed), committed, p.startOffset() - 1);
        System.out.printf("    auto.offset.reset=latest:   recomeça em %d → %s registros perdidos%n", p.endOffset(), fmt(p.endOffset() - committed));

        Partition perfis = new Partition(0);
        Random rnd = new Random(3);
        for (int i = 0; i < 10_000; i++) perfis.append("user-" + rnd.nextInt(1_000), "endereço v" + i, i);
        for (int u = 0; u < 100; u++) perfis.append("user-" + u, null, 10_000 + u);     // tombstones: contas apagadas
        Map<String, String> before = perfis.materialize();
        int sizeBefore = perfis.size();
        long removed = perfis.compact();
        long tombstonesLeft = perfis.read(0, Integer.MAX_VALUE).stream().filter(Record::isTombstone).count();
        Map<String, String> after = perfis.materialize();
        List<Record> sample = perfis.read(0, 5);
        System.out.printf("  compaction de \"perfis\" (10.000 atualizações de 1.000 usuários + 100 deletes): %s → %s registros (removeu %s)%n",
                fmt(sizeBefore), fmt(perfis.size()), fmt(removed));
        System.out.printf("    sobraram %s valores atuais + %s tombstones, que ainda estão no segmento ativo (o último nunca é compactado)%n", fmt(perfis.size() - tombstonesLeft), fmt(tombstonesLeft));
        System.out.printf("    estado reconstruído lendo do zero: %s usuários antes, %s depois, idêntico: %s%n", fmt(before.size()), fmt(after.size()), before.equals(after) ? "sim" : "NÃO");
        System.out.printf("    primeiros offsets que sobraram: %s (os offsets não mudam; o log fica com buracos)%n", sample.stream().map(Record::offset).toList());
        System.out.println("  » Retenção serve para eventos (\"o que aconteceu\"). Compaction serve para estado (\"o valor atual de cada chave\"),");
        System.out.println("    como os tópicos internos __consumer_offsets e os changelogs do Kafka Streams.");
    }

    // ---------- helpers ----------

    static ConsumerGroup runGroup(Topic t, String name, boolean latest) {
        ConsumerGroup g = new ConsumerGroup(name, t, CommitPolicy.AFTER_PROCESSING, RebalanceMode.EAGER, name.hashCode());
        g.rebalanceMs = 0;
        if (latest) for (int p = 0; p < t.partitionCount(); p++) g.committed.put(p, t.partition(p).endOffset());
        g.join("c1");
        g.runUntilDrained(600_000);
        return g;
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
