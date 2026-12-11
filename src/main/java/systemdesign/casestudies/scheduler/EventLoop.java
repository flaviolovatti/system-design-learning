package systemdesign.casestudies.scheduler;

import java.util.PriorityQueue;

/** Relógio simulado de eventos discretos (milissegundos). Determinístico: empate desfeito pela ordem de agendamento. */
final class EventLoop {

    private record Ev(long at, long seq, Runnable action) {
    }

    private final PriorityQueue<Ev> queue = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.seq, b.seq));
    private long seq;
    long now;

    void at(long t, Runnable r) {
        queue.add(new Ev(Math.max(t, now), seq++, r));
    }

    void after(long delay, Runnable r) {
        at(now + delay, r);
    }

    void runUntil(long t) {
        while (!queue.isEmpty() && queue.peek().at <= t) {
            Ev e = queue.poll();
            now = e.at;
            e.action.run();
        }
        now = t;
    }
}
