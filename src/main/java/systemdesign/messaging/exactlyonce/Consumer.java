package systemdesign.messaging.exactlyonce;

import systemdesign.messaging.exactlyonce.Infra.Broker;
import systemdesign.messaging.exactlyonce.Infra.Db;
import systemdesign.messaging.exactlyonce.Infra.EmailProvider;
import systemdesign.messaging.exactlyonce.Infra.Event;
import systemdesign.messaging.exactlyonce.Infra.Faults;

/**
 * O lado de quem CONSOME: para cada PedidoCriado, credita pontos de fidelidade no saldo do cliente.
 * O efeito (saldo) mora no banco do consumidor; a posição de leitura (offset) mora no broker.
 *
 *  AT_MOST_ONCE         commita o offset, depois aplica. Cai no meio → evento PERDIDO.
 *  AT_LEAST_ONCE        aplica, depois commita o offset. Cai no meio → reprocessa → DUPLICADO.
 *  IDEMPOTENT_SEPARATE  confere "já processei este id?", aplica, e registra o id, em passos
 *                       separados. Cai entre aplicar e registrar → duplicado do mesmo jeito.
 *  IDEMPOTENT_ATOMIC    numa ÚNICA transação: confere o id, aplica o efeito e registra o id.
 *                       Ou tudo aconteceu (e o reprocessamento é ignorado), ou nada aconteceu
 *                       (e o reprocessamento aplica). Efeito exatamente uma vez.
 *
 * Isto é "exactly-once" na prática: entrega pelo menos uma vez + processamento idempotente.
 */
final class Consumer {

    enum Mode { AT_MOST_ONCE, AT_LEAST_ONCE, IDEMPOTENT_SEPARATE, IDEMPOTENT_ATOMIC }

    /** Como o e-mail de confirmação é enviado (efeito fora do banco). */
    enum EmailMode { NONE, IN_HANDLER, IN_HANDLER_WITH_KEY, VIA_OUTBOX }

    private static final String GROUP = "fidelidade";

    /** Instrumentação da simulação: quantas vezes o efeito de cada evento ficou durável. */
    final java.util.Map<String, Integer> applied = new java.util.HashMap<>();

    private final Mode mode;
    private final EmailMode emailMode;
    private final Db db;
    private final Broker broker;
    private final Faults faults;
    private final EmailProvider email;

    Consumer(Mode mode, EmailMode emailMode, Db db, Broker broker, Faults faults, EmailProvider email) {
        this.mode = mode;
        this.emailMode = emailMode;
        this.db = db;
        this.broker = broker;
        this.faults = faults;
        this.email = email;
    }

    /** Consome tudo, reiniciando do último offset commitado a cada queda. */
    void consumeAll() {
        while (true) {
            try {
                for (int off = broker.committedOffset(GROUP); off < broker.log.size(); off++) {
                    handle(broker.log.get(off), off);
                }
                if (emailMode == EmailMode.VIA_OUTBOX) sendPendingEmails();
                return;
            } catch (Infra.Crash c) {
                // o processo reinicia: a memória se perde, banco e broker continuam
            }
        }
    }

    private void handle(Event e, int off) {
        switch (mode) {
            case AT_MOST_ONCE -> {
                broker.commitOffset(GROUP, off + 1);
                faults.point("depois de commitar o offset, antes de aplicar");
                credit(e);
                maybeEmail(e);
            }
            case AT_LEAST_ONCE -> {
                credit(e);
                maybeEmail(e);
                faults.point("depois de aplicar, antes de commitar o offset");
                broker.commitOffset(GROUP, off + 1);
            }
            case IDEMPOTENT_SEPARATE -> {
                if (db.get("processados", e.id()) == null) {
                    credit(e);
                    maybeEmail(e);
                    faults.point("depois de aplicar, antes de registrar o id");
                    db.put("processados", e.id(), "1");
                }
                faults.point("depois de registrar, antes de commitar o offset");
                broker.commitOffset(GROUP, off + 1);
            }
            case IDEMPOTENT_ATOMIC -> {
                Db.Tx tx = db.begin();
                if (tx.get("processados", e.id()) == null) {
                    String k = "saldo:" + e.key().split("-")[0];         // cliente do pedido ("c17-00042" → c17)
                    long cur = Long.parseLong(tx.get("saldos", k) == null ? "0" : tx.get("saldos", k));
                    tx.put("saldos", k, String.valueOf(cur + e.amount()));
                    tx.put("processados", e.id(), "1");
                    if (emailMode == EmailMode.VIA_OUTBOX) tx.put("emails_pendentes", e.id(), "cliente-" + e.key());
                    if (emailMode == EmailMode.IN_HANDLER || emailMode == EmailMode.IN_HANDLER_WITH_KEY) {
                        sendEmail(e);                                    // fora da transação!
                        faults.point("depois do e-mail, antes do commit");
                    }
                    faults.point("antes do commit da transação");
                    tx.commit();                                         // efeito + id, juntos
                    applied.merge(e.id(), 1, Integer::sum);
                }
                faults.point("depois do commit, antes de commitar o offset");
                broker.commitOffset(GROUP, off + 1);
            }
        }
    }

    private void credit(Event e) {
        String k = "saldo:" + e.key().split("-")[0];
        long cur = Long.parseLong(db.get("saldos", k) == null ? "0" : db.get("saldos", k));
        db.put("saldos", k, String.valueOf(cur + e.amount()));           // autocommit
        applied.merge(e.id(), 1, Integer::sum);
    }

    private void maybeEmail(Event e) {
        if (emailMode == EmailMode.IN_HANDLER || emailMode == EmailMode.IN_HANDLER_WITH_KEY) sendEmail(e);
    }

    private void sendEmail(Event e) {
        email.send("cliente-" + e.key(), emailMode == EmailMode.IN_HANDLER_WITH_KEY ? e.id() : null);
    }

    /** Outbox do consumidor para o e-mail: o envio usa o id do evento como chave de idempotência. */
    private void sendPendingEmails() {
        for (var row : new java.util.TreeMap<>(db.table("emails_pendentes")).entrySet()) {
            if (db.get("emails_enviados", row.getKey()) != null) continue;
            email.send(row.getValue(), row.getKey());
            faults.point("e-mail enviado, antes de marcar");
            db.put("emails_enviados", row.getKey(), "1");
        }
    }

    long totalCredited() {
        return db.table("saldos").values().stream().mapToLong(Long::parseLong).sum();
    }
}
