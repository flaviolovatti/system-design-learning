package systemdesign.messaging.saga;

import systemdesign.messaging.saga.Services.Inventory;
import systemdesign.messaging.saga.Services.Orders;
import systemdesign.messaging.saga.Services.Payments;
import systemdesign.messaging.saga.Services.Result;
import systemdesign.messaging.saga.Services.Shipping;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;

/**
 * A mesma saga por COREOGRAFIA: não há orquestrador. Cada serviço escuta eventos e publica
 * os seus. O fluxo (e as compensações) surge da soma das reações:
 *
 *   PedidoCriado        → Estoque reserva   → EstoqueReservado | EstoqueIndisponível
 *   EstoqueReservado    → Pagamento cobra   → PagamentoAprovado | PagamentoRecusado
 *   PagamentoAprovado   → Pedidos aprova    → PedidoAprovado → Envio despacha
 *   PagamentoRecusado   → Estoque libera    → EstoqueLiberado
 *   EstoqueLiberado / EstoqueIndisponível → Pedidos cancela → PedidoCancelado
 *
 * Em produção cada evento sairia pela outbox do serviço (exemplo 14). Aqui, uma fila em memória.
 */
final class Choreography {

    record Event(String type, String saga) {}

    private final Deque<Event> bus = new ArrayDeque<>();
    private final Orders orders;
    private final Inventory inventory;
    private final Payments payments;
    private final Shipping shipping;
    private final Consumer<String> trace;

    Choreography(Orders o, Inventory i, Payments p, Shipping s, Consumer<String> trace) {
        this.orders = o;
        this.inventory = i;
        this.payments = p;
        this.shipping = s;
        this.trace = trace;
    }

    void placeOrder(String saga, String card) {
        orders.create(saga);
        publish("Pedidos", new Event("PedidoCriado", saga));
        while (!bus.isEmpty()) {
            Event e = bus.poll();
            switch (e.type()) {
                case "PedidoCriado" -> publish("Estoque", new Event(
                        inventory.reserve(e.saga(), 1) == Result.OK ? "EstoqueReservado" : "EstoqueIndisponível", e.saga()));
                case "EstoqueReservado" -> publish("Pagamento", new Event(
                        payments.charge(e.saga(), card, 100) == Result.OK ? "PagamentoAprovado" : "PagamentoRecusado", e.saga()));
                case "PagamentoAprovado" -> {
                    orders.approve(e.saga());
                    inventory.confirm(e.saga());
                    publish("Pedidos", new Event("PedidoAprovado", e.saga()));
                }
                case "PedidoAprovado" -> {
                    while (shipping.ship(e.saga()) != Result.OK) { /* retentável */ }
                    publish("Envio", new Event("PedidoDespachado", e.saga()));
                }
                case "PagamentoRecusado" -> {
                    inventory.release(e.saga());
                    publish("Estoque", new Event("EstoqueLiberado", e.saga()));
                }
                case "EstoqueLiberado", "EstoqueIndisponível" -> {
                    orders.reject(e.saga());
                    publish("Pedidos", new Event("PedidoCancelado", e.saga()));
                }
                default -> { /* PedidoDespachado, PedidoCancelado: ninguém mais reage */ }
            }
        }
    }

    private void publish(String from, Event e) {
        trace.accept(String.format("%-9s publica %s", from, e.type()));
        bus.add(e);
    }
}
