package systemdesign.messaging.pubsub;

import static systemdesign.common.Console.title;

import systemdesign.messaging.pubsub.Subscription.OverflowPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo de pub/sub em 8 cenários: tópico × fila, fan-out na escrita × na leitura, índice de filtros,
 * assinante lento, push × pull, prazo de ack e duplicatas, ordenação por chave e consumidores numa assinatura.
 * Tudo em memória e em tempo simulado, com sementes fixas. Acompanhe com docs/messaging/80-pubsub.html.
 */
public class PubSubDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_topicVsQueue();
        scenario2_writeVsReadFanout();
        scenario3_filterIndex();
        scenario4_slowSubscriber();
        scenario5_pushVsPull();
        scenario6_ackDeadline();
        scenario7_orderingKey();
        scenario8_consumersInSubscription();
    }

    static Message msg(long id, long at, String... kv) {
        return new Message(id, null, Filter.of(kv).equals(), 1024, at);
    }

    /** Fila: cada mensagem vai para UM consumidor. Tópico: cada assinatura recebe a sua cópia. */
    static void scenario1_topicVsQueue() {
        title("Cenário 1 — Fila × tópico: 900 eventos \"pedido criado\"");
        // fila: 3 consumidores competem
        Subscription queue = new Subscription("fila-pedidos", Filter.ALL, Integer.MAX_VALUE, OverflowPolicy.RETAIN);
        for (int i = 0; i < 900; i++) queue.offer(msg(i, 0));
        int[] perConsumer = new int[3];
        for (int i = 0; queue.poll() != null; i++) perConsumer[i % 3]++;
        System.out.printf("  fila com 3 consumidores:      c1=%d  c2=%d  c3=%d  → %d processamentos (cada evento uma vez)%n",
                perConsumer[0], perConsumer[1], perConsumer[2], perConsumer[0] + perConsumer[1] + perConsumer[2]);
        // tópico: 3 assinaturas independentes, cada uma com sua fila
        FanoutTopic topic = new FanoutTopic();
        for (String s : List.of("estoque", "email", "analytics"))
            topic.subscribe(new Subscription(s, Filter.ALL, Integer.MAX_VALUE, OverflowPolicy.RETAIN));
        for (int i = 0; i < 900; i++) topic.publish(msg(i, 0));
        StringBuilder sb = new StringBuilder();
        for (Subscription s : topic.subs) sb.append(String.format("%s=%d  ", s.name, s.enqueued));
        System.out.printf("  tópico com 3 assinaturas:     %s→ %d cópias%n", sb, topic.copiesWritten);
        // tópico + grupo: a assinatura "email" tem 3 workers que dividem as 900 cópias
        Subscription email = topic.subs.get(1);
        int[] w = new int[3];
        for (int i = 0; email.poll() != null; i++) w[i % 3]++;
        System.out.printf("  e dentro de \"email\", 3 workers dividem a assinatura: %d / %d / %d%n", w[0], w[1], w[2]);
        System.out.println("  Tópico = um evento para VÁRIOS interessados; fila (ou assinatura com vários workers) = divide o trabalho.");
    }

    /** Fan-out na escrita copia para cada assinatura; no log, a cópia é única e cada um guarda um offset. */
    static void scenario2_writeVsReadFanout() {
        title("Cenário 2 — Fan-out na escrita × na leitura: 10.000 mensagens de 1 KB");
        String[] tipos = new String[10];
        for (int i = 0; i < 10; i++) tipos[i] = "t" + i;
        System.out.printf("  %-28s %6s %14s %14s %14s %14s%n", "", "assin.", "cópias/escritas", "armazenado", "lidas p/ assin.", "entregues úteis");
        for (boolean filtered : new boolean[]{false, true}) {
            for (int n : new int[]{1, 10, 100}) {
                Random rnd = new Random(2);
                FanoutTopic ft = new FanoutTopic();
                LogTopic lt = new LogTopic();
                List<Filter> fs = new ArrayList<>();
                for (int s = 0; s < n; s++) {
                    Filter f = filtered ? Filter.of("tipo", tipos[s % 10]) : Filter.ALL;
                    fs.add(f);
                    ft.subscribe(new Subscription("s" + s, f, Integer.MAX_VALUE, OverflowPolicy.RETAIN));
                    lt.subscribe("s" + s);
                }
                for (int i = 0; i < 10_000; i++) {
                    Message m = msg(i, 0, "tipo", tipos[rnd.nextInt(10)]);
                    ft.publish(m);
                    lt.append(m);
                }
                long useful = 0;
                for (int s = 0; s < n; s++) useful += lt.read("s" + s, fs.get(s), Integer.MAX_VALUE).size();
                String label = filtered ? "com filtro tipo=tN (10%)" : "sem filtro";
                System.out.printf("  %-28s %6d %14s %14s %14s %14s   ← escrita (uma fila por assinatura)%n",
                        label, n, fmt(ft.copiesWritten), mb(sumBytes(ft)), "—", fmt(ft.copiesWritten));
                System.out.printf("  %-28s %6d %14s %14s %14s %14s   ← leitura (log + %d offsets)%n",
                        "", n, fmt(lt.log.size()), mb(lt.storedBytes), fmt(lt.recordsRead), fmt(useful), lt.offsets.size());
            }
        }
        System.out.println();
        System.out.println("  Amplificação na saída (premissa: 1.000 msg/s de 1 KB, sem filtro, todas as assinaturas consomem):");
        for (int n : new int[]{1, 10, 50}) {
            long perSec = 1000L * n;
            double gbDay = perSec * 1024.0 * 86_400 / 1e9;
            System.out.printf("    %3d assinaturas → %,7d entregas/s, %,7.1f GB/dia de saída%n", n, perSec, gbDay);
        }
        System.out.println("  Filtro no broker corta cópias e saída; no log, o consumidor ainda lê tudo e descarta o que não quer.");
    }

    static long sumBytes(FanoutTopic t) {
        long b = 0;
        for (Subscription s : t.subs) b += s.storedBytes;
        return b;
    }

    /** Avaliar 10.000 filtros por mensagem não escala; o índice por predicado âncora olha só os candidatos. */
    static void scenario3_filterIndex() {
        title("Cenário 3 — Filtros: 10.000 assinaturas, 2.000 mensagens");
        Random rnd = new Random(3);
        Filter.Index scan = new Filter.Index(), index = new Filter.Index();
        for (int s = 0; s < 10_000; s++) {
            String tipo = "t" + rnd.nextInt(20);
            Filter f = rnd.nextBoolean() ? Filter.of("tipo", tipo) : Filter.of("tipo", tipo, "regiao", "r" + rnd.nextInt(5));
            scan.add(f);
            index.add(f);
        }
        long matchedScan = 0, matchedIndex = 0;
        for (int i = 0; i < 2_000; i++) {
            Map<String, String> attrs = Map.of("tipo", "t" + rnd.nextInt(20), "regiao", "r" + rnd.nextInt(5), "canal", "app");
            matchedScan += scan.scan(attrs).size();
            matchedIndex += index.match(attrs).size();
        }
        System.out.printf("  varredura: %,12d avaliações de filtro (%,d por mensagem) → %,d entregas%n",
                scan.evaluations, scan.evaluations / 2_000, matchedScan);
        System.out.printf("  índice:    %,12d avaliações de filtro (%,d por mensagem) → %,d entregas%n",
                index.evaluations, index.evaluations / 2_000, matchedIndex);
        System.out.printf("  mesmas entregas: %s; %.0f× menos trabalho na publicação.%n",
                matchedScan == matchedIndex ? "sim" : "NÃO", (double) scan.evaluations / index.evaluations);
    }

    /** Um assinante lento não pode travar os outros: cada assinatura tem fila e política próprias. */
    static void scenario4_slowSubscriber() {
        title("Cenário 4 — Assinante lento: publica 100/s por 60 s; A e B consomem 100/s, C só 20/s");
        System.out.printf("  %-34s %9s %9s %9s %9s %9s %9s %11s%n", "política para C", "publicadas", "recusadas", "A receb.", "B receb.", "C receb.", "C fila", "C perdidas");
        record Case(String label, OverflowPolicy p, int cap, boolean globalBackpressure) { }
        for (Case c : List.of(
                new Case("reter tudo (fila sem teto)", OverflowPolicy.RETAIN, Integer.MAX_VALUE, false),
                new Case("teto 1.000, descarta a mais velha", OverflowPolicy.DROP_OLDEST, 1_000, false),
                new Case("expira > 30 s para a DLQ", OverflowPolicy.EXPIRE_TO_DLQ, Integer.MAX_VALUE, false),
                new Case("teto 1.000, freia o publicador", OverflowPolicy.RETAIN, 1_000, true))) {
            FanoutTopic t = new FanoutTopic();
            Subscription a = t.subscribe(new Subscription("A", Filter.ALL, c.cap, c.p));
            Subscription b = t.subscribe(new Subscription("B", Filter.ALL, c.cap, c.p));
            Subscription s = t.subscribe(new Subscription("C", Filter.ALL, c.cap, c.p));
            for (Subscription x : t.subs) x.maxAgeMs = 30_000;
            long rejected = 0, maxAgeC = 0, id = 0;
            for (int sec = 0; sec < 60; sec++) {
                for (int i = 0; i < 100; i++) {
                    long now = sec * 1000L + i * 10;
                    if (c.globalBackpressure && t.subs.stream().anyMatch(Subscription::full)) { rejected++; continue; }
                    t.publish(msg(id++, now));
                }
                long end = sec * 1000L + 999;
                for (Subscription x : t.subs) x.expire(end);
                for (int i = 0; i < 100; i++) a.poll();
                for (int i = 0; i < 100; i++) b.poll();
                for (int i = 0; i < 20; i++) {
                    Message m = s.poll();
                    if (m != null) maxAgeC = Math.max(maxAgeC, end - m.publishedAt());
                }
            }
            System.out.printf("  %-34s %9s %9s %9s %9s %9s %9s %11s   idade máx. entregue a C: %.1f s%n", c.label,
                    fmt(t.published), fmt(rejected), fmt(a.delivered), fmt(b.delivered), fmt(s.delivered), fmt(s.queue.size()),
                    fmt(s.dropped + s.deadLettered) + (s.deadLettered > 0 ? " (DLQ)" : ""), maxAgeC / 1000.0);
        }
        System.out.println("  Freiar o publicador pelo mais lento derruba A e B de 6.000 para 2.180 recebidas: o lento contamina todos.");
    }

    static void scenario5_pushVsPull() {
        title("Cenário 5 — Push × pull: 1 consumidor de 20 ms (50/s), 60 s de chegadas Poisson");
        System.out.printf("  %-40s %6s %10s %9s %8s %9s %10s %10s%n", "modo", "carga", "mensagens", "envios", "recusas", "consultas", "vazias", "p50 / p99");
        String[] labels = {"push sem controle de fluxo (503+backoff)", "push com 1 pendente (controle de fluxo)",
                "pull curto (lote 10, espera 500 ms)", "pull longo (lote 10, segura até 20 s)"};
        for (double rate : new double[]{5, 45}) {
            Delivery.Mode[] modes = Delivery.Mode.values();
            for (int i = 0; i < modes.length; i++) {
                Delivery.Result r = Delivery.run(modes[i], rate, 60_000, 20, 5);
                boolean pull = modes[i].name().startsWith("PULL");
                System.out.printf("  %-40s %4.0f/s %10s %9s %8s %9s %10s %4.0f / %,5.0f ms%n", labels[i], rate, fmt(r.msgs()),
                        fmt(r.attempts()), pull ? "—" : fmt(r.rejected()), pull ? fmt(r.polls()) : "—",
                        pull ? fmt(r.emptyPolls()) : "—", r.p50(), r.p99());
            }
        }
        System.out.println("  Push sem controle desperdiça envios quando o consumidor está ocupado; pull curto paga latência e consultas vazias.");
    }

    static void scenario6_ackDeadline() {
        title("Cenário 6 — At-least-once: 1.000 msgs, 4 workers, prazo de ack 10 s; 5% levam 15 s, 95% levam 2 s");
        System.out.printf("  %-44s %10s %12s %10s %14s %14s %9s%n", "caso", "execuções", "reentregas", "duplicatas", "efeitos s/ dedup", "efeitos c/ dedup", "tempo");
        for (AckDeadline.Result r : List.of(
                AckDeadline.run("prazo fixo, sem quedas", 1000, 4, 10_000, false, 0, 6),
                AckDeadline.run("renova o prazo enquanto processa", 1000, 4, 10_000, true, 0, 6),
                AckDeadline.run("renova o prazo, 2% caem antes do ack", 1000, 4, 10_000, true, 0.02, 6))) {
            System.out.printf("  %-44s %10s %12s %10s %14s %14s %7.1f s%n", r.label(), fmt(r.executions()), fmt(r.redeliveries()),
                    fmt(r.duplicateExecutions()), fmt(r.effectsWithoutDedup()), fmt(r.effectsWithDedup()), r.drainMs() / 1000.0);
        }
        System.out.println("  Renovar o prazo elimina reentregas por lentidão; quedas antes do ack sempre duplicam — só idempotência resolve.");
    }

    static void scenario7_orderingKey() {
        title("Cenário 7 — Ordenação por chave: eventos de pedidos (seq 1..5), 4 workers, 5–50 ms cada");
        for (int hot : new int[]{0, 500}) {
            var evs = Ordering.events(200, 5, hot);
            for (boolean ok : new boolean[]{false, true}) {
                Ordering.Result r = Ordering.run(ok ? "com chave de ordenação" : "sem chave (qualquer worker)", evs, 4, ok, 7);
                System.out.printf("  %-30s %-28s %,5d msgs: %3d de %d chaves fora de ordem, esvazia em %5.1f s%n",
                        hot == 0 ? "200 chaves × 5" : "+ pedido-0 com 505 eventos", r.label(), r.messages(),
                        r.keysOutOfOrder(), r.keys(), r.drainMs() / 1000.0);
            }
        }
        System.out.println("  A ordem custa paralelismo: uma chave quente vira uma fila de um worker só.");
    }

    static void scenario8_consumersInSubscription() {
        title("Cenário 8 — Consumidores numa assinatura: 6.000 msgs de 10 ms, log com 6 partições × fila compartilhada");
        for (double hotShare : new double[]{0, 0.30}) {
            long[] pp = ConsumerGroups.perPartition(6_000, 6, hotShare, 8);
            System.out.printf("  %s — mensagens por partição: %s%n", hotShare == 0 ? "chaves uniformes" : "30% numa chave quente",
                    java.util.Arrays.toString(pp));
            System.out.printf("    %12s %18s %9s %18s%n", "consumidores", "log particionado", "ociosos", "fila compartilhada");
            for (int c : new int[]{1, 2, 4, 6, 8, 12}) {
                ConsumerGroups.Result r = ConsumerGroups.run(pp, c, 10);
                System.out.printf("    %12d %16.1f s %9d %16.1f s%n", c, r.partitionedMs() / 1000.0, r.idle(), r.sharedMs() / 1000.0);
            }
        }
        System.out.println("  No log, paralelismo ≤ partições e a partição quente dita o tempo; na fila, escala até o fim (sem ordem por chave).");
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String mb(long bytes) {
        return String.format("%,.1f MB", bytes / 1_048_576.0);
    }
}
