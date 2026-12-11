package systemdesign.messaging.eventsourcing;

import systemdesign.messaging.eventsourcing.Events.Event;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Event store: um log append-only, organizado em "streams" (um por agregado, aqui uma conta).
 *
 *  - Cada evento de um stream tem uma VERSÃO (1, 2, 3…). Cada evento do store inteiro tem uma
 *    posição global (seq), usada pelas projeções para saber até onde já leram.
 *  - append(stream, expectedVersion, eventos): CONTROLE DE CONCORRÊNCIA OTIMISTA. Quem quer
 *    gravar diz "estou partindo da versão N". Se o stream já estiver em outra versão, alguém
 *    gravou no meio: recusa (ConcurrencyException) e o chamador recarrega e tenta de novo.
 *    É o "UPDATE … WHERE versão = N" do event sourcing, e substitui locks.
 *  - Nada é atualizado nem apagado. O estado atual é uma CONSEQUÊNCIA dos eventos.
 */
final class EventStore {

    record Stored(String stream, long version, long seq, long at, Event event) {}

    static final class ConcurrencyException extends RuntimeException {
        ConcurrencyException(String stream, long expected, long actual) {
            super(String.format("%s: esperava a versão %d, mas está na %d", stream, expected, actual), null, false, false);
        }
    }

    private final Map<String, List<Stored>> streams = new HashMap<>();
    private final List<Stored> all = new ArrayList<>();
    private final LongSupplier clock;

    EventStore(LongSupplier clock) {
        this.clock = clock;
    }

    /** Anexa os eventos ao stream; devolve a posição global do último. */
    synchronized long append(String stream, long expectedVersion, List<Event> events) {
        List<Stored> s = streams.computeIfAbsent(stream, k -> new ArrayList<>());
        if (s.size() != expectedVersion) throw new ConcurrencyException(stream, expectedVersion, s.size());
        for (Event e : events) {
            Stored st = new Stored(stream, s.size() + 1, all.size() + 1, clock.getAsLong(), e);
            s.add(st);
            all.add(st);
        }
        return all.size();
    }

    /** Eventos do stream com versão maior que {@code afterVersion}. */
    synchronized List<Stored> read(String stream, long afterVersion) {
        List<Stored> s = streams.getOrDefault(stream, List.of());
        return List.copyOf(s.subList((int) Math.min(afterVersion, s.size()), s.size()));
    }

    /** Todos os eventos do store depois da posição global {@code afterSeq} (para projeções). */
    synchronized List<Stored> readAll(long afterSeq, int max) {
        int from = (int) Math.min(afterSeq, all.size());
        return List.copyOf(all.subList(from, Math.min(all.size(), from + max)));
    }

    synchronized long lastSeq() {
        return all.size();
    }

    synchronized long version(String stream) {
        return streams.getOrDefault(stream, List.of()).size();
    }
}
