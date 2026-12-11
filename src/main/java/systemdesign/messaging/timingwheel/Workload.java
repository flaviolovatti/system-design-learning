package systemdesign.messaging.timingwheel;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Carga típica de timeouts: requisições chegam o tempo todo, cada uma agenda um timeout, e a grande
 * maioria responde antes e CANCELA o timer. O relógio é simulado, de 1 em 1 ms.
 */
final class Workload {

    record Result(String name, long ops, int peakStored, long scheduled, long fired, long cancelled,
                  double avgDelayMs, long maxDelayMs, double wallMs) {
        double opsPerTimer() {
            return (double) ops / scheduled;
        }
    }

    private Workload() {
    }

    /**
     * @param perMs        requisições por milissegundo
     * @param durationMs   por quanto tempo chegam requisições
     * @param timeoutMinMs  prazo mínimo de cada timeout
     * @param timeoutMaxMs  prazo máximo (igual ao mínimo = todos iguais)
     * @param cancelRatio  fração que responde antes e cancela (entre 5 e 500 ms depois)
     */
    static Result requests(TimerService s, int perMs, long durationMs, long timeoutMinMs, long timeoutMaxMs, double cancelRatio, long seed) {
        Random rnd = new Random(seed);
        List<TimerTask> all = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<TimerTask>[] cancelsAt = new List[(int) (durationMs + 600)];
        long id = 0;
        int peak = 0;
        long t0 = System.nanoTime();
        long end = durationMs + timeoutMaxMs + 200;
        for (long now = 0; now <= end; now++) {
            if (now < durationMs) {
                for (int i = 0; i < perMs; i++) {
                    long timeout = timeoutMinMs + (timeoutMaxMs > timeoutMinMs ? rnd.nextInt((int) (timeoutMaxMs - timeoutMinMs + 1)) : 0);
                    TimerTask t = s.schedule(id++, now + timeout, null);
                    all.add(t);
                    if (rnd.nextDouble() < cancelRatio) {
                        int at = (int) (now + 5 + rnd.nextInt(496));
                        if (cancelsAt[at] == null) cancelsAt[at] = new ArrayList<>();
                        cancelsAt[at].add(t);
                    }
                }
            }
            if (now < cancelsAt.length && cancelsAt[(int) now] != null) {
                for (TimerTask t : cancelsAt[(int) now]) s.cancel(t);
                cancelsAt[(int) now] = null;
            }
            s.advanceTo(now);
            peak = Math.max(peak, s.size());
        }
        double wall = (System.nanoTime() - t0) / 1e6;
        return summarize(s.name(), s.ops(), peak, all, wall);
    }

    static Result summarize(String name, long ops, int peak, List<TimerTask> all, double wallMs) {
        long fired = 0, cancelled = 0, maxDelay = 0;
        double sumDelay = 0;
        for (TimerTask t : all) {
            if (t.fired) {
                fired++;
                long d = t.firedAt - t.deadline;
                sumDelay += d;
                maxDelay = Math.max(maxDelay, d);
            }
            if (t.cancelled) cancelled++;
        }
        return new Result(name, ops, peak, all.size(), fired, cancelled, fired == 0 ? 0 : sumDelay / fired, maxDelay, wallMs);
    }
}
