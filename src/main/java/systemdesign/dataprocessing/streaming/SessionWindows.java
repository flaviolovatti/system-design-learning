package systemdesign.dataprocessing.streaming;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Janelas de sessão por usuário: uma sessão termina depois de {@code gapMs} sem eventos.
 *
 * Diferente das fixas, o tamanho não é conhecido de antemão. Cada evento abre uma sessão [t, t + gap);
 * se ela encosta numa sessão existente, as duas se FUNDEM. Com eventos fora de ordem, um evento atrasado
 * que cai no buraco entre duas sessões junta as duas numa só: o resultado muda depois de "pronto".
 */
final class SessionWindows {

    record Session(long start, long end, int events) {
    }

    private final long gapMs;
    private final Map<String, TreeMap<Long, long[]>> byUser = new HashMap<>();   // usuário → início → {fim, eventos}
    long merges;

    SessionWindows(long gapMs) {
        this.gapMs = gapMs;
    }

    void process(Event e) {
        TreeMap<Long, long[]> s = byUser.computeIfAbsent(e.user(), u -> new TreeMap<>());
        long start = e.eventTime(), end = e.eventTime() + gapMs, events = 1;
        int touched = 0;                                                  // quantas sessões existentes o evento encosta
        Map.Entry<Long, long[]> before = s.floorEntry(start);
        if (before != null && before.getValue()[0] >= start) {           // encosta na sessão anterior
            start = before.getKey();
            end = Math.max(end, before.getValue()[0]);
            events += before.getValue()[1];
            s.remove(before.getKey());
            touched++;
        }
        Map.Entry<Long, long[]> after;
        while ((after = s.ceilingEntry(start)) != null && after.getKey() <= end) {   // engole as seguintes
            end = Math.max(end, after.getValue()[0]);
            events += after.getValue()[1];
            s.remove(after.getKey());
            touched++;
        }
        if (touched >= 2) merges += touched - 1;                         // caiu no buraco entre sessões: juntou-as
        s.put(start, new long[]{end, events});
    }

    List<Session> sessions(String user) {
        List<Session> out = new ArrayList<>();
        byUser.getOrDefault(user, new TreeMap<>()).forEach((k, v) -> out.add(new Session(k, v[0] - gapMs, (int) v[1])));
        return out;
    }

    long totalSessions() {
        return byUser.values().stream().mapToLong(TreeMap::size).sum();
    }
}
