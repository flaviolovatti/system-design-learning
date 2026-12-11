package systemdesign.casestudies.payments;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Webhooks: o provedor avisa mudanças de estado por HTTP, e a entrega é pelo menos uma vez e sem ordem garantida.
 * O mesmo evento pode chegar duas vezes, e CAPTURADO pode chegar antes de AUTORIZADO.
 *
 * Dois consumidores:
 *  - ingênuo: o estado é o do último evento recebido, e cada REEMBOLSADO lança um estorno;
 *  - correto: dedup pelo id do evento + máquina de estados que só anda para frente
 *    (um evento "mais velho" que o estado atual é ignorado), e o estorno é idempotente pelo id do pagamento.
 */
final class Webhooks {

    enum Type { AUTORIZADO, CAPTURADO, REEMBOLSADO }

    record Event(String eventId, String paymentId, Type type, long cents) {
    }

    interface Consumer {
        void handle(Event e);

        Type state(String paymentId);

        int refundsBooked(String paymentId);
    }

    /** Aplica tudo como chega. */
    static final class Naive implements Consumer {
        private final Map<String, Type> state = new HashMap<>();
        private final Map<String, Integer> refunds = new HashMap<>();

        public void handle(Event e) {
            state.put(e.paymentId(), e.type());
            if (e.type() == Type.REEMBOLSADO) refunds.merge(e.paymentId(), 1, Integer::sum);   // devolve o dinheiro de novo a cada cópia
        }

        public Type state(String p) {
            return state.get(p);
        }

        public int refundsBooked(String p) {
            return refunds.getOrDefault(p, 0);
        }
    }

    /** Dedup por id de evento + estado que só avança. */
    static final class Correct implements Consumer {
        private final Set<String> seen = new HashSet<>();
        private final Map<String, Type> state = new HashMap<>();
        private final Map<String, Integer> refunds = new HashMap<>();
        int duplicatesIgnored, staleIgnored;

        public void handle(Event e) {
            if (!seen.add(e.eventId())) { duplicatesIgnored++; return; }
            Type cur = state.get(e.paymentId());
            if (cur != null && e.type().ordinal() <= cur.ordinal()) { staleIgnored++; return; }   // chegou atrasado: já estamos adiante
            state.put(e.paymentId(), e.type());
            if (e.type() == Type.REEMBOLSADO) refunds.merge(e.paymentId(), 1, Integer::sum);
        }

        public Type state(String p) {
            return state.get(p);
        }

        public int refundsBooked(String p) {
            return refunds.getOrDefault(p, 0);
        }
    }
}
