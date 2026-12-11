package systemdesign.messaging.eventsourcing;

import systemdesign.messaging.eventsourcing.Events.ContaAberta;
import systemdesign.messaging.eventsourcing.Events.Depositado;
import systemdesign.messaging.eventsourcing.Events.Event;
import systemdesign.messaging.eventsourcing.Events.Sacado;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * O LADO DE LEITURA do CQRS: projeções (read models).
 *
 * Cada projeção lê os eventos do store em ordem e mantém uma visão pronta para UMA consulta:
 *   Saldos        conta → saldo            (tela inicial do app)
 *   Extrato       conta → linhas formatadas (tela de extrato)
 *   Movimento     dia → total depositado    (relatório do banco)
 *
 * Elas são DESCARTÁVEIS: tudo que têm veio dos eventos. Uma projeção com bug se corrige
 * apagando e reprocessando desde o evento 1; uma projeção nova nasce já com todo o histórico.
 *
 * O Projector lê em lotes e guarda até onde leu (checkpoint). Entre um lote e outro, a
 * projeção está ATRASADA em relação ao lado de escrita: consistência eventual.
 */
final class Projections {

    interface Projection {
        void handle(EventStore.Stored s);

        void reset();
    }

    /** Saldo por conta. {@code buggy}: a versão 1, que esquece os saques de tarifa. */
    static final class Balances implements Projection {
        final Map<String, Long> balance = new HashMap<>();
        boolean buggy;

        public void handle(EventStore.Stored s) {
            switch (Events.Upcaster.upcast(s.event())) {
                case Depositado d -> balance.merge(s.stream(), d.centavos(), Long::sum);
                case Sacado w -> {
                    if (buggy && w.descricao().startsWith("tarifa")) return;   // o bug
                    balance.merge(s.stream(), -w.centavos(), Long::sum);
                }
                default -> balance.putIfAbsent(s.stream(), 0L);
            }
        }

        public void reset() { balance.clear(); }
    }

    static final class Statement implements Projection {
        final Map<String, List<String>> lines = new HashMap<>();

        public void handle(EventStore.Stored s) {
            String line = switch (Events.Upcaster.upcast(s.event())) {
                case ContaAberta a -> "conta aberta para " + a.titular();
                case Depositado d -> String.format("+ R$ %10s  %s", Account.money(d.centavos()), d.descricao());
                case Sacado w -> String.format("− R$ %10s  %s", Account.money(w.centavos()), w.descricao());
                default -> "?";
            };
            lines.computeIfAbsent(s.stream(), k -> new ArrayList<>()).add(String.format("v%-2d %s", s.version(), line));
        }

        public void reset() { lines.clear(); }
    }

    /** Uma projeção que ninguém pediu no começo: total depositado por "dia" (aqui, a cada 1.000 ms). */
    static final class DailyDeposits implements Projection {
        final Map<Long, Long> perDay = new TreeMap<>();

        public void handle(EventStore.Stored s) {
            if (Events.Upcaster.upcast(s.event()) instanceof Depositado d) perDay.merge(s.at() / 1000, d.centavos(), Long::sum);
        }

        public void reset() { perDay.clear(); }
    }

    /** Alimenta uma projeção a partir do store, em lotes, com checkpoint. */
    static final class Projector {
        final Projection projection;
        long checkpoint;                                     // última posição global processada

        Projector(Projection p) { this.projection = p; }

        int catchUp(EventStore store, int batch) {
            List<EventStore.Stored> events = store.readAll(checkpoint, batch);
            for (EventStore.Stored s : events) {
                projection.handle(s);
                checkpoint = s.seq();
            }
            return events.size();
        }

        void rebuild(EventStore store) {
            projection.reset();
            checkpoint = 0;
            while (catchUp(store, 10_000) > 0) { /* reprocessa tudo desde o evento 1 */ }
        }
    }

    private Projections() {}
}
