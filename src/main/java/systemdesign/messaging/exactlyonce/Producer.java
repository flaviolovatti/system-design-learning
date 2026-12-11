package systemdesign.messaging.exactlyonce;

import systemdesign.messaging.exactlyonce.Infra.Broker;
import systemdesign.messaging.exactlyonce.Infra.Db;
import systemdesign.messaging.exactlyonce.Infra.Event;
import systemdesign.messaging.exactlyonce.Infra.Faults;

import java.util.List;
import java.util.TreeMap;

/**
 * O lado de quem PUBLICA: o serviço de pedidos grava o pedido no banco e precisa avisar os
 * outros serviços com um evento "PedidoCriado".
 *
 *  DB_THEN_PUBLISH  grava no banco, depois publica. Cai no meio → pedido sem evento (PERDIDO).
 *  PUBLISH_THEN_DB  publica, depois grava. Cai no meio → evento de um pedido que não existe (FANTASMA).
 *     Essas duas são a "escrita dupla" (dual write): dois sistemas, sem transação entre eles.
 *     Não há ordem que resolva.
 *
 *  OUTBOX           grava o pedido E uma linha na tabela "outbox" na MESMA transação do banco.
 *                   Um processo separado (relay) lê a outbox e publica. O evento nunca se perde
 *                   (a linha está no banco) e nunca é fantasma (só existe se o pedido existe).
 *                   Mas o relay pode cair depois de publicar e antes de marcar como enviado:
 *                   ao voltar, publica de novo → DUPLICADO. Entrega "pelo menos uma vez".
 *
 * Com o broker deduplicando pelo id do evento (o id da linha da outbox), as republicações do
 * relay são descartadas.
 */
final class Producer {

    enum Mode { DB_THEN_PUBLISH, PUBLISH_THEN_DB, OUTBOX }

    private final Mode mode;
    private final Db db;
    private final Broker broker;
    private final Faults faults;

    Producer(Mode mode, Db db, Broker broker, Faults faults) {
        this.mode = mode;
        this.db = db;
        this.broker = broker;
        this.faults = faults;
    }

    /** Uma requisição "criar pedido". Pode lançar Crash em qualquer ponto. */
    void createOrder(String orderId, long amount) {
        Event e = new Event("evt-" + orderId, "PedidoCriado", orderId, amount);
        switch (mode) {
            case DB_THEN_PUBLISH -> {
                db.put("pedidos", orderId, String.valueOf(amount));       // commit do pedido
                faults.point("depois de gravar o pedido, antes de publicar");
                broker.publish(e);
            }
            case PUBLISH_THEN_DB -> {
                broker.publish(e);
                faults.point("depois de publicar, antes de gravar o pedido");
                db.put("pedidos", orderId, String.valueOf(amount));
            }
            case OUTBOX -> {
                Db.Tx tx = db.begin();
                tx.put("pedidos", orderId, String.valueOf(amount));
                tx.put("outbox", e.id(), orderId + ":" + amount);          // mesma transação
                faults.point("antes do commit");
                tx.commit();                                               // os dois, ou nenhum
            }
        }
    }

    /**
     * O relay da outbox: publica as linhas pendentes, em ordem, e marca como enviadas.
     * Em produção, é um poller ("SELECT … WHERE sent = false") ou CDC lendo o log do banco (Debezium).
     */
    static void relay(Db db, Broker broker, Faults faults) {
        for (var row : new TreeMap<>(db.table("outbox")).entrySet()) {
            if (db.get("outbox_enviados", row.getKey()) != null) continue;
            String[] p = row.getValue().split(":");
            broker.publish(new Event(row.getKey(), "PedidoCriado", p[0], Long.parseLong(p[1])));
            faults.point("relay: depois de publicar, antes de marcar como enviado");
            db.put("outbox_enviados", row.getKey(), "1");
        }
    }

    /** Roda o relay até a outbox esvaziar, reiniciando depois de cada queda. */
    static void relayUntilDone(Db db, Broker broker, Faults faults) {
        while (true) {
            try {
                relay(db, broker, faults);
                return;
            } catch (Infra.Crash c) {
                // o relay reinicia e continua das linhas ainda não marcadas
            }
        }
    }

    static List<String> describeLog(Broker b) {
        return b.log.stream().map(Event::id).toList();
    }
}
