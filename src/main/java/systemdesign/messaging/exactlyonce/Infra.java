package systemdesign.messaging.exactlyonce;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * A infraestrutura simulada: um banco com transações, um broker (log de eventos com offsets),
 * um provedor de e-mail e um injetor de falhas.
 *
 * Tudo vive na memória, mas com a semântica que importa:
 *   - o banco só torna as escritas visíveis no commit; uma queda antes do commit apaga tudo;
 *   - o broker é um log append-only; o consumidor guarda até onde leu (offset commitado);
 *   - uma queda ({@link Crash}) derruba o processo no ponto em que estava. O que já foi
 *     commitado no banco ou publicado no broker continua lá; o que estava na memória some.
 */
final class Infra {

    /** O processo caiu neste ponto. */
    static final class Crash extends RuntimeException {
        Crash(String point) { super(point, null, false, false); }
    }

    /** Decide quando cair: aleatório (Monte Carlo) ou num ponto escolhido (cenários passo a passo). */
    static final class Faults {
        private final Random rng;
        private final double probability;
        private String forcedPoint;
        long crashes;

        Faults(long seed, double probability) {
            this.rng = new Random(seed);
            this.probability = probability;
        }

        static Faults never() { return new Faults(0, 0); }

        Faults crashOnceAt(String point) {
            forcedPoint = point;
            return this;
        }

        void point(String name) {
            if (name.equals(forcedPoint)) {
                forcedPoint = null;
                crashes++;
                throw new Crash(name);
            }
            if (probability > 0 && rng.nextDouble() < probability) {
                crashes++;
                throw new Crash(name);
            }
        }
    }

    /** Banco com transações (isolamento simplificado: um processo por vez). */
    static final class Db {
        private final Map<String, Map<String, String>> tables = new HashMap<>();

        Tx begin() { return new Tx(); }

        String get(String table, String key) { return tables.getOrDefault(table, Map.of()).get(key); }

        Map<String, String> table(String table) { return tables.computeIfAbsent(table, t -> new HashMap<>()); }

        /** Escrita fora de transação (autocommit): fica visível na hora. */
        void put(String table, String key, String value) { table(table).put(key, value); }

        final class Tx {
            private final Map<String, Map<String, String>> staged = new HashMap<>();
            private boolean done;

            String get(String table, String key) {
                Map<String, String> t = staged.get(table);
                if (t != null && t.containsKey(key)) return t.get(key);
                return Db.this.get(table, key);
            }

            void put(String table, String key, String value) {
                staged.computeIfAbsent(table, x -> new HashMap<>()).put(key, value);
            }

            /** Tudo ou nada: as escritas ficam visíveis juntas. */
            void commit() {
                if (done) throw new IllegalStateException("já commitada");
                staged.forEach((t, rows) -> table(t).putAll(rows));
                done = true;
            }
        }
    }

    record Event(String id, String type, String key, long amount) {}

    /** Log de eventos. Com dedupe, ignora um evento cujo id já foi publicado (como o deduplication ID do SQS FIFO). */
    static final class Broker {
        final List<Event> log = new ArrayList<>();
        private final Set<String> seen = new HashSet<>();
        private final boolean dedupe;
        private final Map<String, Integer> committedOffsets = new HashMap<>();
        long dedupedPublishes;

        Broker(boolean dedupe) { this.dedupe = dedupe; }

        void publish(Event e) {
            if (dedupe && !seen.add(e.id())) {
                dedupedPublishes++;
                return;
            }
            log.add(e);
        }

        int committedOffset(String group) { return committedOffsets.getOrDefault(group, 0); }

        void commitOffset(String group, int offset) { committedOffsets.put(group, offset); }
    }

    /** Provedor de e-mail externo. Com chave de idempotência, ignora reenvios da mesma chave. */
    static final class EmailProvider {
        final Map<String, Integer> sentPerRecipient = new HashMap<>();
        private final Set<String> keys = new HashSet<>();

        void send(String to, String idempotencyKey) {
            if (idempotencyKey != null && !keys.add(idempotencyKey)) return;
            sentPerRecipient.merge(to, 1, Integer::sum);
        }

        long duplicates() {
            return sentPerRecipient.values().stream().filter(n -> n > 1).mapToLong(n -> n - 1).sum();
        }
    }
}
