package systemdesign.messaging.eventsourcing;

import systemdesign.messaging.eventsourcing.Events.Event;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Carrega e grava contas no event store, com snapshots opcionais.
 *
 *   carregar:  último snapshot (se houver) + eventos DEPOIS dele
 *   executar:  agregado decide → append com expectedVersion = versão carregada
 *              conflito? recarrega e tenta de novo; a regra de negócio é revalidada
 *              com o estado novo, então o segundo saque concorrente é recusado de verdade
 *
 * Snapshot é só um cache: dá para apagar todos e reconstruir dos eventos.
 */
final class Repository {

    private final EventStore store;
    private final int snapshotEvery;                     // 0 = sem snapshots
    private final Map<String, Account.Snapshot> snapshots = new HashMap<>();
    long conflicts;

    Repository(EventStore store, int snapshotEvery) {
        this.store = store;
        this.snapshotEvery = snapshotEvery;
    }

    Account load(String id) {
        Account.Snapshot snap = snapshots.get(id);
        Account a = snap == null ? new Account() : Account.fromSnapshot(snap);
        for (EventStore.Stored s : store.read(id, a.version())) a.apply(s.event());
        return a;
    }

    /** Executa um comando com controle de concorrência otimista. Devolve a posição global gravada. */
    long execute(String id, Function<Account, List<Event>> command) {
        for (int attempt = 1; ; attempt++) {
            Account a = load(id);
            List<Event> events = command.apply(a);            // pode lançar DomainException
            try {
                long seq = store.append(id, a.version(), events);
                maybeSnapshot(id);
                return seq;
            } catch (EventStore.ConcurrencyException e) {
                conflicts++;
                if (attempt == 50) throw e;          // sob muita disputa, desiste depois de 50
            }
        }
    }

    private void maybeSnapshot(String id) {
        if (snapshotEvery <= 0) return;
        long v = store.version(id);
        Account.Snapshot cur = snapshots.get(id);
        if (v - (cur == null ? 0 : cur.version()) >= snapshotEvery) snapshots.put(id, load(id).snapshot());
    }

    void clearSnapshots() { snapshots.clear(); }
}
