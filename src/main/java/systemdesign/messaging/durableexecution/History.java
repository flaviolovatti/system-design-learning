package systemdesign.messaging.durableexecution;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Histórico append-only de uma execução (um "run"). Num motor real, fica num banco replicado. */
public final class History {

    private final List<Event> events = new ArrayList<>();
    private final List<Event> commands = new ArrayList<>();

    Event append(Event.Kind kind, int cmd, String name, String data, long time) {
        Event e = new Event(events.size() + 1, kind, cmd, name, data, time);
        events.add(e);
        if (kind.isCommand()) commands.add(e);
        return e;
    }

    public List<Event> events() {
        return Collections.unmodifiableList(events);
    }

    public int size() {
        return events.size();
    }

    /** O comando de índice {@code i}, ou null se o código ainda não chegou lá. */
    Event command(int i) {
        return i < commands.size() ? commands.get(i) : null;
    }

    int commandCount() {
        return commands.size();
    }

    /** Primeiro evento de resultado (não comando) que se refere ao comando {@code cmd}. */
    Event resultOf(int cmd) {
        for (Event e : events) if (e.cmd() == cmd && !e.kind().isCommand() && e.kind() != Event.Kind.TIMER_CANCELED) return e;
        return null;
    }

    boolean has(Event.Kind kind, int cmd) {
        for (Event e : events) if (e.kind() == kind && e.cmd() == cmd) return true;
        return false;
    }
}
