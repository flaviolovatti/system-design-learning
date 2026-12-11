package systemdesign.casestudies.collabedit;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Relógio e rede simulados (eventos discretos, determinístico para uma semente).
 *
 *  - Cada mensagem leva a latência do remetente ± 20%.
 *  - Os canais são FIFO por par (como uma conexão TCP/WebSocket): uma mensagem nunca ultrapassa a
 *    anterior do mesmo remetente para o mesmo destino. O OT com servidor depende disso.
 *  - Um participante pode ficar offline: o que ele manda e o que mandam para ele espera a volta.
 */
final class Net {

    private record Ev(double t, long seq, Runnable r) {
    }

    private final PriorityQueue<Ev> queue = new PriorityQueue<>(Comparator.comparingDouble(Ev::t).thenComparingLong(Ev::seq));
    private final Map<String, Double> lastArrival = new HashMap<>();
    private final Map<Integer, Double> offlineUntil = new HashMap<>();
    final Random rng;
    double now;
    long messages;
    private long seq;

    Net(long seed) {
        this.rng = new Random(seed);
    }

    void at(double t, Runnable r) {
        queue.add(new Ev(t, seq++, r));
    }

    void after(double d, Runnable r) {
        at(now + d, r);
    }

    void offline(int site, double from, double until) {
        at(from, () -> offlineUntil.put(site, until));
    }

    boolean isOffline(int site) {
        return now < offlineUntil.getOrDefault(site, -1.0);
    }

    void send(int from, int to, double latencyMs, Runnable deliver) {
        messages++;
        double depart = Math.max(now, offlineUntil.getOrDefault(from, -1.0));
        double t = depart + latencyMs * (0.8 + 0.4 * rng.nextDouble());
        String k = from + ">" + to;
        t = Math.max(t, lastArrival.getOrDefault(k, 0.0) + 1e-6);
        lastArrival.put(k, t);
        double arrive = t;
        at(arrive, () -> {
            double until = offlineUntil.getOrDefault(to, -1.0);
            if (now < until) {
                double later = Math.max(until, lastArrival.getOrDefault(k, 0.0)) + 1e-6;
                lastArrival.put(k, later);
                at(later, deliver);                    // destino offline: espera a reconexão, na ordem
            } else {
                deliver.run();
            }
        });
    }

    void run() {
        while (!queue.isEmpty()) {
            Ev e = queue.poll();
            now = e.t();
            e.r().run();
        }
    }
}
