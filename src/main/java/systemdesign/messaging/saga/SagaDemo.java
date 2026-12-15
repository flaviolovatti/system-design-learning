package systemdesign.messaging.saga;

import static systemdesign.common.Console.title;

import systemdesign.messaging.saga.Orchestrator.Status;
import systemdesign.messaging.saga.Orchestrator.Step;
import systemdesign.messaging.saga.Services.Crash;
import systemdesign.messaging.saga.Services.Inventory;
import systemdesign.messaging.saga.Services.Orders;
import systemdesign.messaging.saga.Services.Payments;
import systemdesign.messaging.saga.Services.Result;
import systemdesign.messaging.saga.Services.Shipping;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Demo do padrão saga em 6 cenários.
 * Acompanhe a saída junto com docs/messaging/15-saga.html.
 */
public class SagaDemo {

    private static final Consumer<String> PRINT = s -> System.out.println("    " + s);
    private static final Consumer<String> SILENT = s -> {};
    private static final long PRICE = 100;

    /** Os quatro serviços e os passos da saga "fazer pedido". */
    static final class Shop {
        final Orders orders;
        final Inventory inventory;
        final Payments payments;
        final Shipping shipping;
        final java.util.Map<String, String> cardOf = new java.util.HashMap<>();

        Shop(boolean idempotent, int stock, long seed) {
            orders = new Orders(idempotent);
            inventory = new Inventory(idempotent, stock);
            payments = new Payments(idempotent);
            shipping = new Shipping(idempotent, seed);
        }

        /** criar pedido → reservar estoque → cobrar → aprovar (pivô) → enviar (retentável) */
        List<Step> steps() {
            return List.of(
                    new Step("criar pedido", orders::create, orders::reject),
                    new Step("reservar estoque", s -> inventory.reserve(s, 1), inventory::release),
                    new Step("cobrar", s -> payments.charge(s, cardOf.get(s), PRICE), payments::refund),
                    new Step("aprovar pedido", s -> { inventory.confirm(s); return orders.approve(s); }, null),
                    new Step("enviar", shipping::ship, null));
        }

        /** Ordem ERRADA: envia (sem volta) antes de cobrar. */
        List<Step> stepsShipBeforeCharge() {
            return List.of(
                    new Step("criar pedido", orders::create, orders::reject),
                    new Step("reservar estoque", s -> inventory.reserve(s, 1), inventory::release),
                    new Step("enviar", shipping::ship, null),
                    new Step("cobrar", s -> payments.charge(s, cardOf.get(s), PRICE), payments::refund),
                    new Step("aprovar pedido", s -> { inventory.confirm(s); return orders.approve(s); }, null));
        }
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_orchestration();
        scenario2_failureMatrix();
        scenario3_crashRecovery();
        scenario4_choreography();
        scenario5_isolation();
        scenario6_pivot();
    }

    /** Um pedido que dá certo e um com cartão recusado. */
    static void scenario1_orchestration() {
        title("Cenário 1 — Orquestração: um pedido aprovado e um com cartão recusado");
        Shop shop = new Shop(true, 10, 1);
        shop.payments.declinedCards.add("cartão-bloqueado");
        Orchestrator o = new Orchestrator(shop.steps(), 1, 0, PRINT);
        shop.cardOf.put("saga-1", "cartão-ok");
        shop.cardOf.put("saga-2", "cartão-bloqueado");
        o.run("saga-1");
        System.out.println();
        o.run("saga-2");
        System.out.printf("%n  pedidos: %s · estoque: %d de 10 · cobrado: %s%n", shop.orders.status, shop.inventory.stock, shop.payments.charged);
        System.out.println("  » saga-2 reservou 1 unidade e a liberou de volta: o estoque voltou a 9 (só saga-1 levou).");
    }

    /** Onde a saga falha decide o que precisa ser desfeito. */
    static void scenario2_failureMatrix() {
        title("Cenário 2 — Falha em cada passo: o que é desfeito");
        System.out.printf("  %-34s | %-11s | %-7s | %-8s | %-7s | %s%n", "o que falha", "pedido", "estoque", "cobrado", "enviado", "compensações (ordem)");
        record Case(String label, int stock, String card, boolean shippingDown) {}
        for (Case c : List.of(new Case("nada (caminho feliz)", 1, "ok", false),
                new Case("estoque: sem unidades", 0, "ok", false),
                new Case("pagamento: cartão recusado", 1, "bloqueado", false),
                new Case("envio: transportadora instável", 1, "ok", true))) {
            Shop shop = new Shop(true, c.stock(), 3);
            shop.payments.declinedCards.add("bloqueado");
            shop.cardOf.put("s", c.card());
            List<String> comps = new ArrayList<>();
            Orchestrator o = new Orchestrator(shop.steps(), 1, 0, line -> { if (line.contains("compensa ")) comps.add(line.substring(line.indexOf("compensa ") + 9)); });
            o.run("s");
            System.out.printf("  %-34s | %-11s | %-7d | %-8d | %-7d | %s%n", c.label(), shop.orders.status.get("s"), shop.inventory.stock,
                    shop.payments.charged.getOrDefault("s", 0L), shop.shipping.timesShipped("s"), comps.isEmpty() ? "—" : String.join(" → ", comps));
        }
        System.out.print("""
                » Falhou no passo N: compensa N−1, N−2 … 1, nessa ordem. O passo que falhou não precisa ser
                  desfeito, porque não aconteceu.
                » A transportadora fora não cancela o pedido: "enviar" vem depois do pivô ("aprovar pedido") e é
                  repetido até dar certo. Depois de cobrar e aprovar, a saga só anda para frente.
                """.indent(2));
    }

    /** 1.000 pedidos com o orquestrador caindo: serviços idempotentes × não idempotentes. */
    static void scenario3_crashRecovery() {
        title("Cenário 3 — O orquestrador cai: 1.000 pedidos, 3% de queda em cada ponto do fluxo");
        System.out.printf("  %-22s | %-7s | %-9s | %-10s | %-17s | %-15s | %s%n", "serviços", "quedas", "aprovados", "cancelados",
                "cobrança em dobro", "envio em dobro", "estoque confere?");
        for (boolean idem : new boolean[]{false, true}) {
            Shop shop = new Shop(idem, 900, 9);
            Random rng = new Random(5);
            for (int i = 0; i < 1000; i++) shop.cardOf.put("saga-" + i, rng.nextDouble() < 0.05 ? "bloqueado" : "ok");
            shop.payments.declinedCards.add("bloqueado");
            Orchestrator o = new Orchestrator(shop.steps(), 21, 0.03, SILENT);
            for (int i = 0; i < 1000; i++) {
                try {
                    o.run("saga-" + i);
                } catch (Crash c) {
                    o.recoverAll();          // o orquestrador reinicia e retoma o que estava no log
                }
            }
            int approved = 0, cancelled = 0, doubleCharge = 0, doubleShip = 0, moneyKept = 0;
            for (int i = 0; i < 1000; i++) {
                String s = "saga-" + i;
                String st = shop.orders.status.get(s);
                long paid = shop.payments.charged.getOrDefault(s, 0L);
                if ("APROVADO".equals(st)) {
                    approved++;
                    if (paid > PRICE) doubleCharge++;
                    if (shop.shipping.timesShipped(s) > 1) doubleShip++;
                } else {
                    cancelled++;
                    if (paid != 0) moneyKept++;
                }
            }
            boolean stockOk = shop.inventory.stock == 900 - approved;
            System.out.printf("  %-22s | %,7d | %,9d | %,10d | %,17d | %,15d | %s%n", idem ? "idempotentes" : "NÃO idempotentes",
                    o.crashes, approved, cancelled, doubleCharge, doubleShip,
                    stockOk ? "sim" : String.format("não (%d em vez de %d)", shop.inventory.stock, 900 - approved));
        }
        System.out.print("""
                » O log da saga garante que nenhuma saga fica pela metade: depois de cada queda, o orquestrador
                  retoma de onde parou, para frente ou compensando.
                » Mas a queda entre "executou o passo" e "gravou no log" faz o passo rodar de novo. Sem
                  idempotência, isso vira cobrança e envio em dobro, e reservas e liberações repetidas bagunçam
                  o estoque. Com idempotência (chave saga + passo), a repetição devolve o resultado guardado.
                """.indent(2));
    }

    /** O mesmo pedido recusado, só com eventos. */
    static void scenario4_choreography() {
        title("Cenário 4 — Coreografia: o mesmo pedido com cartão recusado, só com eventos");
        Shop shop = new Shop(true, 10, 1);
        shop.payments.declinedCards.add("bloqueado");
        new Choreography(shop.orders, shop.inventory, shop.payments, shop.shipping, PRINT).placeOrder("saga-2", "bloqueado");
        System.out.printf("  pedido: %s · estoque: %d de 10%n", shop.orders.status.get("saga-2"), shop.inventory.stock);
        System.out.print("""
                » Mesmo resultado, sem ninguém no comando. Ótimo para fluxos curtos: cada serviço só conhece os
                  eventos que lhe interessam.
                » O preço: o fluxo não está escrito em lugar nenhum. Para saber "o que acontece quando o pagamento
                  é recusado", é preciso ler os quatro serviços, e é fácil criar ciclos de eventos sem perceber.
                """.indent(2));
    }

    /** Sem isolamento: a reserva de uma saga que vai falhar faz outra perder a venda. */
    static void scenario5_isolation() {
        title("Cenário 5 — Falta de isolamento: a última unidade e um pagamento que vai ser recusado");
        for (boolean lock : new boolean[]{false, true}) {
            Shop shop = new Shop(true, 1, 1);
            shop.inventory.semanticLock = lock;
            shop.payments.declinedCards.add("bloqueado");
            System.out.printf("%n  %s%n", lock ? "COM semantic lock (\"há reserva pendente, tente de novo\")" : "SEM contramedida");
            shop.orders.create("A");
            System.out.printf("    A reserva a última unidade → %s (estoque %d)%n", shop.inventory.reserve("A", 1) == Result.OK ? "reservou" : "falhou", shop.inventory.stock);
            shop.orders.create("B");
            Result rb = shop.inventory.reserve("B", 1);
            System.out.printf("    B tenta reservar → %s%n", rb == Result.FAILED ? "FALHOU: sem estoque → B cancelado" : "PENDENTE: tem reserva em andamento, B espera");
            if (rb == Result.FAILED) shop.orders.reject("B");
            Result ra = shop.payments.charge("A", "bloqueado", PRICE);
            shop.inventory.release("A");
            System.out.printf("    A cobra → %s → compensa: libera a unidade (estoque %d)%n", ra == Result.OK ? "aprovado" : "cartão recusado", shop.inventory.stock);
            shop.orders.reject("A");
            if (rb == Result.TRANSIENT) {
                Result again = shop.inventory.reserve("B", 1);                // TRANSIENT não fica memorizado: pode repetir
                Result paid = shop.payments.charge("B", "ok", PRICE);
                System.out.printf("    B tenta de novo → %s → cobra → %s%n", again == Result.OK ? "reservou" : again, paid == Result.OK ? "aprovado" : paid);
                shop.orders.approve("B");
            }
            System.out.printf("    resultado: A %s, B %s, estoque %d%n", shop.orders.status.get("A"), shop.orders.status.get("B"), shop.inventory.stock);
        }
        System.out.print("""

                » Numa saga, cada passo commita localmente na hora: outras sagas veem o estado intermediário. Aqui,
                  B viu "estoque 0" causado por uma reserva que seria desfeita, e perdeu uma venda que era possível.
                » Contramedidas: semantic lock (marcar como "pendente" e fazer os outros esperarem ou tentarem de
                  novo), reordenar os passos (cobrar antes de reservar) ou aceitar o risco quando ele é barato.
                """.indent(2));
    }

    /** Um passo sem volta antes de um passo que pode falhar. */
    static void scenario6_pivot() {
        title("Cenário 6 — A ordem dos passos: enviar antes de cobrar (1.000 pedidos, 5% de cartões recusados)");
        System.out.printf("  %-38s | %-9s | %-11s | %s%n", "ordem", "aprovados", "cancelados", "enviados sem pagamento");
        for (boolean bad : new boolean[]{true, false}) {
            Shop shop = new Shop(true, 2000, 4);
            Random rng = new Random(6);
            for (int i = 0; i < 1000; i++) shop.cardOf.put("saga-" + i, rng.nextDouble() < 0.05 ? "bloqueado" : "ok");
            shop.payments.declinedCards.add("bloqueado");
            Orchestrator o = new Orchestrator(bad ? shop.stepsShipBeforeCharge() : shop.steps(), 1, 0, SILENT);
            int ok = 0;
            for (int i = 0; i < 1000; i++) if (o.run("saga-" + i) == Status.COMPLETED) ok++;
            System.out.printf("  %-38s | %,9d | %,11d | %,d%n", bad ? "reservar → ENVIAR → cobrar" : "reservar → cobrar → aprovar → enviar", ok, 1000 - ok, o.cannotUndo);
        }
        System.out.print("""
                » Um passo que não pode ser desfeito (enviar a mercadoria, mandar um e-mail, chamar um parceiro sem
                  estorno) é o pivô: tudo que pode falhar tem que vir ANTES dele.
                » Na ordem errada, cada cartão recusado depois do envio vira mercadoria entregue sem pagamento.
                  A saga não tem como compensar o que não tem compensação.
                """.indent(2));
    }
}
