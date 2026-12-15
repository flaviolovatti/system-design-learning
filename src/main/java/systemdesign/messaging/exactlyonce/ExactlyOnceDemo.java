package systemdesign.messaging.exactlyonce;

import static systemdesign.common.Console.title;

import systemdesign.messaging.exactlyonce.Consumer.EmailMode;
import systemdesign.messaging.exactlyonce.Infra.Broker;
import systemdesign.messaging.exactlyonce.Infra.Crash;
import systemdesign.messaging.exactlyonce.Infra.Db;
import systemdesign.messaging.exactlyonce.Infra.EmailProvider;
import systemdesign.messaging.exactlyonce.Infra.Event;
import systemdesign.messaging.exactlyonce.Infra.Faults;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Demo de exactly-once em mensageria em 5 cenários.
 * Acompanhe a saída junto com docs/messaging/14-exactly-once.html.
 */
public class ExactlyOnceDemo {

    private static final int ORDERS = 10_000;
    private static final double CRASH = 0.02;      // 2% de chance de cair em cada ponto perigoso

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_stepByStep();
        Broker outboxLog = scenario2_producers();
        scenario3_consumers(outboxLog);
        scenario4_externalEffects(outboxLog);
        scenario5_endToEnd();
    }

    /** Uma queda em cada ponto perigoso, uma de cada vez. */
    static void scenario1_stepByStep() {
        title("Cenário 1 — Onde cada abordagem quebra (uma queda no pior ponto)");
        record Case(String label, Producer.Mode mode, String point) {}
        for (Case c : new Case[]{
                new Case("grava no banco → publica", Producer.Mode.DB_THEN_PUBLISH, "depois de gravar o pedido, antes de publicar"),
                new Case("publica → grava no banco", Producer.Mode.PUBLISH_THEN_DB, "depois de publicar, antes de gravar o pedido"),
                new Case("outbox (pedido + evento na mesma transação)", Producer.Mode.OUTBOX, "antes do commit")}) {
            Db db = new Db();
            Broker b = new Broker(false);
            Producer p = new Producer(c.mode(), db, b, Faults.never().crashOnceAt(c.point()));
            try { p.createOrder("c1-0001", 100); } catch (Crash e) { /* caiu */ }
            if (c.mode() == Producer.Mode.OUTBOX) Producer.relayUntilDone(db, b, Faults.never());
            boolean order = db.get("pedidos", "c1-0001") != null, event = !b.log.isEmpty();
            String verdict = order == event ? "consistente (" + (order ? "pedido e evento" : "nem pedido, nem evento") + ")"
                    : order ? "PERDIDO: pedido sem evento" : "FANTASMA: evento de um pedido que não existe";
            System.out.printf("  %-44s queda \"%s\"%n  %-44s → %s%n%n", c.label(), c.point(), "", verdict);
        }
        for (boolean dedupe : new boolean[]{false, true}) {
            Db db = new Db();
            Broker b = new Broker(dedupe);
            new Producer(Producer.Mode.OUTBOX, db, b, Faults.never()).createOrder("c1-0002", 100);
            Producer.relayUntilDone(db, b, Faults.never().crashOnceAt("relay: depois de publicar, antes de marcar como enviado"));
            System.out.printf("  %-44s queda no relay depois de publicar%n  %-44s → log do broker: %s%s%n%n",
                    dedupe ? "outbox + broker com deduplicação" : "outbox", "", Producer.describeLog(b),
                    dedupe ? "  (republicação descartada pelo id)" : "  ← DUPLICADO: o relay republicou ao voltar");
        }
        System.out.println("  » Escrita dupla não tem ordem segura: ou perde o evento, ou inventa um.");
        System.out.println("    A outbox troca esses dois problemas por um só, mais fácil: duplicatas.");
    }

    /** 10 mil pedidos com 2% de chance de queda em cada ponto perigoso. */
    static Broker scenario2_producers() {
        title("Cenário 2 — Produtor: 10 mil pedidos, 2% de chance de queda em cada ponto perigoso");
        System.out.printf("  %-34s | %-9s | %-14s | %-9s | %-10s | %s%n", "abordagem", "pedidos", "eventos únicos", "perdidos", "fantasmas", "duplicados no log");
        Broker keep = null;
        record Case(String label, Producer.Mode mode, boolean dedupe) {}
        for (Case c : new Case[]{new Case("grava → publica", Producer.Mode.DB_THEN_PUBLISH, false),
                new Case("publica → grava", Producer.Mode.PUBLISH_THEN_DB, false),
                new Case("outbox + relay", Producer.Mode.OUTBOX, false),
                new Case("outbox + relay + dedupe no broker", Producer.Mode.OUTBOX, true)}) {
            Db db = new Db();
            Broker b = new Broker(c.dedupe());
            Faults f = new Faults(1, CRASH);
            Producer p = new Producer(c.mode(), db, b, f);
            for (int i = 0; i < ORDERS; i++) {
                try { p.createOrder(orderId(i), amount(i)); } catch (Crash e) { /* a requisição falhou */ }
                if (c.mode() == Producer.Mode.OUTBOX && i % 100 == 99) Producer.relayUntilDone(db, b, f);
            }
            if (c.mode() == Producer.Mode.OUTBOX) Producer.relayUntilDone(db, b, f);
            Set<String> orders = db.table("pedidos").keySet();
            Set<String> eventKeys = new HashSet<>();
            b.log.forEach(e -> eventKeys.add(e.key()));
            long lost = orders.stream().filter(o -> !eventKeys.contains(o)).count();
            long ghost = eventKeys.stream().filter(k -> !orders.contains(k)).count();
            long dup = b.log.size() - eventKeys.size();
            System.out.printf("  %-34s | %,9d | %,14d | %,9d | %,10d | %,d%n", c.label(), orders.size(), eventKeys.size(), lost, ghost, dup);
            if (c.mode() == Producer.Mode.OUTBOX && !c.dedupe()) keep = b;
        }
        System.out.print("""
                » "pedidos" é menor que 10 mil porque algumas requisições caíram antes de gravar: o cliente recebeu
                  erro e pode tentar de novo. Isso é correto. O problema são os perdidos e os fantasmas.
                » Com a outbox, todo pedido gerou evento e nenhum evento é fantasma. O que sobra são duplicatas do
                  relay, que o consumidor precisa aguentar (próximo cenário) ou o broker descarta pelo id.
                """.indent(2));
        return keep;
    }

    /** Os eventos da outbox (com duplicatas) consumidos com 2% de quedas por ponto. */
    static void scenario3_consumers(Broker source) {
        title("Cenário 3 — Consumidor: os eventos do log acima (com duplicatas), 2% de queda por ponto");
        Set<String> unique = new HashSet<>();
        source.log.forEach(e -> unique.add(e.id()));
        System.out.printf("  log com %,d eventos (%,d únicos + %,d duplicados vindos do relay)%n%n",
                source.log.size(), unique.size(), source.log.size() - unique.size());
        System.out.printf("  %-36s | %-8s | %-17s | %-22s | %s%n", "consumidor", "quedas", "eventos perdidos", "aplicados a mais", "saldo final correto?");
        long expected = source.log.stream().filter(distinct()).mapToLong(Event::amount).sum();   // cada evento conta uma vez
        for (Consumer.Mode m : Consumer.Mode.values()) {
            Broker b = copyOf(source);
            Db db = new Db();
            Faults f = new Faults(7, CRASH);
            Consumer c = new Consumer(m, EmailMode.NONE, db, b, f, new EmailProvider());
            c.consumeAll();
            long lost = unique.stream().filter(id -> !c.applied.containsKey(id)).count();
            long extra = c.applied.values().stream().mapToLong(n -> n - 1).sum();
            System.out.printf("  %-36s | %,8d | %,17d | %,22d | %s%n", label(m), f.crashes, lost, extra,
                    c.totalCredited() == expected ? "sim" : String.format("não (%+,d pontos)", c.totalCredited() - expected));
        }
        System.out.print("""
                » At-most-once perde eventos (e ainda aplica os duplicados do relay); at-least-once aplica
                  duplicados, tanto os das próprias quedas quanto os que já vieram do relay.
                » Repare no at-most-once: o saldo errou por "só" 220 pontos, mas houve 178 perdidos e 175 a mais.
                  Erros que se compensam escondem o problema de quem só confere o total.
                » Idempotente "em passos separados" parece certo, mas a queda entre aplicar e registrar o id
                  repete o efeito. Só a versão com efeito e id na MESMA transação acerta o saldo.
                """.indent(2));
    }

    /** E-mail de confirmação: um efeito que não cabe na transação do banco. */
    static void scenario4_externalEffects(Broker source) {
        title("Cenário 4 — Efeito externo: e-mail de confirmação (consumidor transacional, 2% de queda por ponto)");
        Set<String> unique = new HashSet<>();
        source.log.forEach(e -> unique.add(e.key()));
        System.out.printf("  %-48s | %-18s | %s%n", "como o e-mail é enviado", "e-mails duplicados", "pedidos sem e-mail");
        record Case(String label, EmailMode mode) {}
        for (Case c : new Case[]{new Case("dentro do handler, antes do commit", EmailMode.IN_HANDLER),
                new Case("dentro do handler, com chave de idempotência", EmailMode.IN_HANDLER_WITH_KEY),
                new Case("outbox do consumidor + chave de idempotência", EmailMode.VIA_OUTBOX)}) {
            Broker b = copyOf(source);
            EmailProvider email = new EmailProvider();
            Consumer con = new Consumer(Consumer.Mode.IDEMPOTENT_ATOMIC, c.mode(), new Db(), b, new Faults(11, CRASH), email);
            con.consumeAll();
            long missing = unique.stream().filter(k -> !email.sentPerRecipient.containsKey("cliente-" + k)).count();
            System.out.printf("  %-48s | %,18d | %,d%n", c.label(), email.duplicates(), missing);
        }
        System.out.print("""
                » O banco desfaz uma transação que não commitou; o e-mail já enviado, não. Se o handler cai entre
                  enviar e commitar, o evento é reprocessado e o e-mail sai de novo.
                » A saída: o provedor aceitar uma chave de idempotência (o id do evento), ou gravar "e-mail pendente"
                  na mesma transação e enviar depois por um relay, de novo uma outbox, agora no consumidor.
                """.indent(2));
    }

    /** Tudo junto: outbox com duplicatas → broker sem dedupe → consumidor transacional com outbox de e-mail. */
    static void scenario5_endToEnd() {
        title("Cenário 5 — De ponta a ponta, com quedas em todos os lugares");
        Db orderDb = new Db(), loyaltyDb = new Db();
        Broker b = new Broker(false);
        Faults f = new Faults(2026, CRASH);
        Producer p = new Producer(Producer.Mode.OUTBOX, orderDb, b, f);
        for (int i = 0; i < ORDERS; i++) {
            try { p.createOrder(orderId(i), amount(i)); } catch (Crash e) { /* o cliente recebe erro */ }
            if (i % 100 == 99) Producer.relayUntilDone(orderDb, b, f);
        }
        Producer.relayUntilDone(orderDb, b, f);
        EmailProvider email = new EmailProvider();
        Consumer c = new Consumer(Consumer.Mode.IDEMPOTENT_ATOMIC, EmailMode.VIA_OUTBOX, loyaltyDb, b, f, email);
        c.consumeAll();

        Map<String, Long> expectedPerCustomer = new HashMap<>();
        orderDb.table("pedidos").forEach((id, amt) -> expectedPerCustomer.merge("saldo:" + id.split("-")[0], Long.parseLong(amt), Long::sum));
        boolean balancesOk = expectedPerCustomer.entrySet().stream()
                .allMatch(e -> String.valueOf(e.getValue()).equals(loyaltyDb.get("saldos", e.getKey())));
        long oneEmailEach = orderDb.table("pedidos").keySet().stream().filter(id -> email.sentPerRecipient.getOrDefault("cliente-" + id, 0) == 1).count();
        int orders = orderDb.table("pedidos").size();

        System.out.printf("  %,d quedas no total (produtor, relay e consumidor)%n", f.crashes);
        System.out.printf("  %,d pedidos gravados → %,d eventos no log (%,d duplicados)%n", orders, b.log.size(), b.log.size() - orders);
        System.out.printf("  saldos dos %d clientes iguais à soma dos seus pedidos: %s%n", expectedPerCustomer.size(), balancesOk ? "sim, todos" : "NÃO");
        System.out.printf("  pedidos com exatamente 1 e-mail: %,d de %,d%n", oneEmailEach, orders);
        System.out.println("  » A entrega teve perdas evitadas e duplicatas de sobra; o EFEITO aconteceu exatamente uma vez.");
        System.out.println("    Exactly-once é isto: pelo menos uma vez na entrega + idempotência no processamento.");
    }

    // ---------- helpers ----------

    private static String orderId(int i) {
        return String.format("c%d-%05d", i % 50, i);                 // 50 clientes
    }

    private static long amount(int i) {
        return 10 + (i * 37L) % 90;
    }

    private static java.util.function.Predicate<Event> distinct() {
        Set<String> seen = new HashSet<>();
        return e -> seen.add(e.id());
    }

    private static Broker copyOf(Broker source) {
        Broker b = new Broker(false);
        source.log.forEach(b::publish);
        return b;
    }

    private static String label(Consumer.Mode m) {
        return switch (m) {
            case AT_MOST_ONCE -> "at-most-once (offset antes)";
            case AT_LEAST_ONCE -> "at-least-once (offset depois)";
            case IDEMPOTENT_SEPARATE -> "idempotente, em passos separados";
            case IDEMPOTENT_ATOMIC -> "idempotente, numa transação";
        };
    }
}
