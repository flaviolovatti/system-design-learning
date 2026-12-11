package systemdesign.resilience.backpressure;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Limite de concorrência do lado de quem chama: no máximo {@code limit} requisições em voo para o servidor.
 * Passou disso, recusa na hora, sem nem tentar.
 *
 * O servidor aqui não se protege (fila ilimitada). No meio da simulação ele fica 2,5 vezes mais lento
 * (uma dependência degradou): a capacidade cai de 400/s para 160/s, e ninguém avisa.
 *
 *  - FIXO: um número escolhido uma vez. Alto demais vira fila escondida dentro do servidor.
 *  - AIMD (como o controle de congestionamento do TCP): resposta rápida → limite + 1/limite
 *    (cresce ~1 por "rodada"); resposta lenta → limite × 0,9 (no máximo uma vez a cada 100 ms).
 *    É a ideia do Netflix concurrency-limits: descobrir a capacidade medindo a latência, sem configurá-la.
 */
final class AdaptiveLimit {

    record Phase(String name, double goodput, double p99, double rejectedPct, double avgLimit, double avgInFlight) {
    }

    private record Event(double time, long seq, Runnable action) {
    }

    private final PriorityQueue<Event> events = new PriorityQueue<>((a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private final Random rng = new Random(5);
    private final boolean adaptive;
    private final double targetMs;
    private double limit;
    private double now, lastDecrease = -1e9;
    private long seq;
    private int inFlight, busy;
    private final ArrayDeque<double[]> serverQueue = new ArrayDeque<>();   // {enviada em, deadline}
    private final int workers = 4;
    private final double timeoutMs = 500;

    // estatísticas por fase
    private final double[] phaseEnd;
    private final long[] offered, ok, rejected;
    private final double[] limitArea, inFlightArea;
    private final List<List<Double>> lat = new ArrayList<>();
    private double lastSample;

    private AdaptiveLimit(boolean adaptive, double startLimit, double targetMs, double[] phaseEnd) {
        this.adaptive = adaptive;
        this.limit = startLimit;
        this.targetMs = targetMs;
        this.phaseEnd = phaseEnd;
        int n = phaseEnd.length;
        offered = new long[n];
        ok = new long[n];
        rejected = new long[n];
        limitArea = new double[n];
        inFlightArea = new double[n];
        for (int i = 0; i < n; i++) lat.add(new ArrayList<>());
    }

    /** Duas fases de 30 s: servidor normal (10 ms) e degradado (25 ms). Os 5 primeiros segundos de cada fase não contam. */
    static List<Phase> run(boolean adaptive, double startLimit, double rate) {
        AdaptiveLimit s = new AdaptiveLimit(adaptive, startLimit, 50, new double[]{30_000, 60_000});
        s.at(s.exp(1000 / rate), () -> s.arrival(rate));
        while (!s.events.isEmpty() && s.events.peek().time <= 60_000) {
            Event e = s.events.poll();
            s.sample(e.time);
            s.now = e.time;
            e.action.run();
        }
        s.sample(60_000);
        List<Phase> out = new ArrayList<>();
        String[] names = {"normal (400/s)", "degradado (160/s)"};
        for (int i = 0; i < 2; i++) {
            double secs = 25;
            List<Double> l = s.lat.get(i);
            Collections.sort(l);
            double p99 = l.isEmpty() ? Double.NaN : l.get(Math.min(l.size() - 1, (int) (0.99 * l.size())));
            out.add(new Phase(names[i], s.ok[i] / secs, p99, 100.0 * s.rejected[i] / Math.max(1, s.offered[i]),
                    s.limitArea[i] / 25_000, s.inFlightArea[i] / 25_000));
        }
        return out;
    }

    private int phase(double t) {
        return t < phaseEnd[0] ? 0 : 1;
    }

    private boolean counts(double t) {
        double start = phase(t) == 0 ? 5_000 : 35_000;
        return t >= start;
    }

    private void sample(double t) {
        if (counts(lastSample) && phase(lastSample) == phase(t)) {
            limitArea[phase(t)] += limit * (t - lastSample);
            inFlightArea[phase(t)] += inFlight * (t - lastSample);
        }
        lastSample = t;
    }

    private double serviceMean() {
        return now < phaseEnd[0] ? 10 : 25;
    }

    private void arrival(double rate) {
        int p = phase(now);
        boolean c = counts(now);
        if (c) offered[p]++;
        if (inFlight >= Math.floor(limit)) {
            if (c) rejected[p]++;                      // recusa local, imediata
        } else {
            inFlight++;
            double sent = now;
            if (busy < workers) startService(sent);
            else serverQueue.addLast(new double[]{sent});
        }
        at(now + exp(1000 / rate), () -> arrival(rate));
    }

    private void startService(double sent) {
        busy++;
        at(now + exp(serviceMean()), () -> done(sent));
    }

    private void done(double sent) {
        busy--;
        inFlight--;
        double latency = now - sent;
        int p = phase(sent);
        if (counts(sent) && phase(now) == p && latency <= timeoutMs) {
            ok[p]++;
            lat.get(p).add(latency);
        }
        if (adaptive) {
            if (latency <= targetMs) limit += 1 / limit;
            else if (now - lastDecrease > 100) {
                limit = Math.max(1, limit * 0.9);
                lastDecrease = now;
            }
        }
        double[] next = serverQueue.pollFirst();
        if (next != null) startService(next[0]);
    }

    private void at(double t, Runnable r) {
        events.add(new Event(t, seq++, r));
    }

    private double exp(double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }
}
