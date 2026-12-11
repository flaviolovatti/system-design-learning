package systemdesign.messaging.twophasecommit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Relógio, rede e disco simulados (eventos discretos, determinístico para uma semente).
 *
 *  - Mensagem: {@code latencyMs} ± 10%. Para um nó fora do ar, é perdida.
 *  - fsync: {@code fsyncMs}. Um registro no log só é durável quando o fsync termina, e só então o
 *    protocolo pode seguir (votar, decidir, confirmar). É isso que torna o 2PC seguro e caro.
 *  - Linha do tempo: as ações relevantes são registradas para a demo imprimir.
 */
final class Sim {

    private record Event(double time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> queue = new PriorityQueue<>((a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private final Map<String, Boolean> up = new HashMap<>();
    private final Random rng = new Random(7);
    final List<String> timeline = new ArrayList<>();
    double latencyMs = 1, fsyncMs = 2;
    double now;
    long messages, fsyncs;
    boolean trace = true;
    private long seq;

    void register(String name) {
        up.put(name, true);
    }

    boolean isUp(String name) {
        return up.getOrDefault(name, true);
    }

    void setUp(String name, boolean value) {
        up.put(name, value);
    }

    void after(double delayMs, Runnable r) {
        queue.add(new Event(now + delayMs, seq++, r));
    }

    void send(String from, String to, String what, Runnable onDeliver) {
        if (!isUp(from)) return;
        messages++;
        double lat = latencyMs * (0.9 + 0.2 * rng.nextDouble());
        after(lat, () -> {
            if (!isUp(to)) {
                log(from + " → " + to + ": " + what + "  (perdida: " + to + " fora do ar)");
                return;
            }
            log(from + " → " + to + ": " + what);
            onDeliver.run();
        });
    }

    /** Grava no log durável: a continuação só roda depois do fsync. */
    void fsync(String who, String record, Runnable then) {
        fsyncs++;
        after(fsyncMs, () -> {
            if (!isUp(who)) return;              // caiu durante o fsync: o registro não ficou durável
            log(who + " grava no log: " + record);
            then.run();
        });
    }

    void log(String s) {
        if (trace) timeline.add(String.format("t=%8.1f ms  %s", now, s));
    }

    void runUntil(double t) {
        while (!queue.isEmpty() && queue.peek().time <= t) {
            Event e = queue.poll();
            now = e.time;
            e.action.run();
        }
        now = t;
    }

    void runAll() {
        runUntil(Double.MAX_VALUE / 2);
    }
}
