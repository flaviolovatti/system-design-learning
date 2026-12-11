package systemdesign.messaging.saga;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Os quatro serviços do fluxo de pedido. Cada um tem o SEU banco e só faz transações locais.
 * Não existe transação que englobe os quatro: é por isso que existe a saga.
 *
 * Cada operação recebe o id da saga. Com {@code idempotent = true}, o serviço lembra as
 * operações já feitas (pela chave saga + operação) e uma repetição devolve o mesmo resultado
 * sem refazer. É obrigatório: depois de uma queda, o orquestrador repete o passo em que estava.
 */
final class Services {

    enum Result { OK, FAILED, TRANSIENT }

    /** O orquestrador caiu neste ponto. */
    static final class Crash extends RuntimeException {
        Crash(String p) { super(p, null, false, false); }
    }

    /** Base: memória de operações já feitas, para idempotência. */
    abstract static class Service {
        final boolean idempotent;
        private final Map<String, Result> done = new HashMap<>();

        Service(boolean idempotent) { this.idempotent = idempotent; }

        /** Executa uma vez por chave; repetições devolvem o resultado guardado. */
        Result once(String key, java.util.function.Supplier<Result> op) {
            if (idempotent && done.containsKey(key)) return done.get(key);
            Result r = op.get();
            if (idempotent && r != Result.TRANSIENT) done.put(key, r);
            return r;
        }
    }

    static final class Orders extends Service {
        final Map<String, String> status = new HashMap<>();

        Orders(boolean idem) { super(idem); }

        Result create(String saga) { return once(saga + ":create", () -> { status.put(saga, "PENDENTE"); return Result.OK; }); }

        Result approve(String saga) { return once(saga + ":approve", () -> { status.put(saga, "APROVADO"); return Result.OK; }); }

        Result reject(String saga) { return once(saga + ":reject", () -> { status.put(saga, "CANCELADO"); return Result.OK; }); }
    }

    static final class Inventory extends Service {
        int stock;
        final Map<String, Integer> reservations = new HashMap<>();
        boolean semanticLock;                      // Cenário 5: avisa "há reservas pendentes, tente de novo"
        long timesReserved, timesReleased;

        Inventory(boolean idem, int stock) { super(idem); this.stock = stock; }

        Result reserve(String saga, int qty) {
            return once(saga + ":reserve", () -> {
                if (stock < qty) return semanticLock && !reservations.isEmpty() ? Result.TRANSIENT : Result.FAILED;
                stock -= qty;
                reservations.merge(saga, qty, Integer::sum);
                timesReserved++;
                return Result.OK;
            });
        }

        Result release(String saga) {
            return once(saga + ":release", () -> {
                Integer q = idempotent ? reservations.remove(saga) : reservations.get(saga);
                if (q != null) { stock += q; timesReleased++; }
                return Result.OK;
            });
        }

        /** A reserva vira venda: some da lista de pendentes. */
        void confirm(String saga) { reservations.remove(saga); }
    }

    static final class Payments extends Service {
        final Map<String, Long> charged = new HashMap<>();    // saga → total cobrado (pode passar do valor, se duplicar)
        final Set<String> declinedCards = new HashSet<>();
        long charges, refunds;

        Payments(boolean idem) { super(idem); }

        Result charge(String saga, String card, long amount) {
            return once(saga + ":charge", () -> {
                if (declinedCards.contains(card)) return Result.FAILED;
                charged.merge(saga, amount, Long::sum);
                charges++;
                return Result.OK;
            });
        }

        Result refund(String saga) {
            return once(saga + ":refund", () -> {
                Long v = charged.get(saga);
                if (v != null && v > 0) { charged.put(saga, 0L); refunds++; }
                return Result.OK;
            });
        }
    }

    /** Envio: depois que sai, não volta. Falhas transitórias (transportadora fora) em 20% das vezes. */
    static final class Shipping extends Service {
        final List<String> shipped = new ArrayList<>();
        private final Random rng;

        Shipping(boolean idem, long seed) { super(idem); this.rng = new Random(seed); }

        Result ship(String saga) {
            return once(saga + ":ship", () -> {
                if (rng.nextDouble() < 0.2) return Result.TRANSIENT;
                shipped.add(saga);
                return Result.OK;
            });
        }

        long timesShipped(String saga) { return shipped.stream().filter(saga::equals).count(); }
    }
}
