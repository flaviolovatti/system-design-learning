package systemdesign.resilience.backpressure;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Um servidor com capacidade fixa, simulado por eventos discretos (determinístico para uma semente).
 *
 *  - {@code workers} atendimentos em paralelo, cada um com tempo de serviço exponencial de média
 *    {@code meanServiceMs}. Com 4 workers e 10 ms, a capacidade é 400 requisições/s.
 *  - Chegadas Poisson à taxa {@code rate} (requisições/s).
 *  - O cliente desiste depois de {@code timeoutMs}. Uma resposta depois disso é trabalho jogado fora.
 *
 * Throughput conta tudo que o servidor terminou. GOODPUT conta só o que chegou ao cliente a tempo:
 * é o número que importa, e é ele que despenca numa sobrecarga mal tratada.
 */
final class OverloadSim {

    static final class Req {
        double arrival;           // primeira tentativa (o relógio do cliente começa aqui)
        double enqueued;          // entrada na fila desta tentativa
        double deadline;
        boolean critical;
        int attempt;
        /** A chamada lógica do cliente (a primeira tentativa). Retentativas apontam para ela. */
        Req origin = this;
        boolean done;
    }

    static final class Config {
        int workers = 4;
        double meanServiceMs = 10;
        double timeoutMs = 500;
        double rate;
        double durationMs = 60_000;
        double warmupMs = 10_000;
        double criticalShare = 0;
        int maxRetries = 0;
        /** Retentativas permitidas só até 10% das primeiras tentativas (o orçamento do exemplo 08). */
        boolean retryBudget = false;
        /** O cliente, ao estourar o timeout, manda OUTRA requisição. A antiga continua na fila do servidor (zumbi). */
        boolean retryOnTimeout = false;
        /** Pico de carga: entre spikeFromMs e spikeToMs a taxa vira spikeRate. */
        double spikeFromMs = -1, spikeToMs = -1, spikeRate;
        long seed = 1;
        Supplier<QueuePolicy> policy = QueuePolicy.Unbounded::new;

        Config rate(double r) {
            rate = r;
            return this;
        }

        Config policy(Supplier<QueuePolicy> p) {
            policy = p;
            return this;
        }
    }

    static final class Stats {
        double measureMs;
        long arrivals, firstAttempts, retries, ok, late, rejected, dropped;
        long criticalOffered, criticalOk, bestOffered, bestOk;
        double busyMs, wastedMs, inSystemArea, queueArea;
        final List<Double> okLatency = new ArrayList<>();
        final List<Double> sojourn = new ArrayList<>();
        final List<Double> okTimes = new ArrayList<>();

        /** Goodput (respostas a tempo por segundo) entre {@code fromMs} e {@code toMs}. */
        double goodputBetween(double fromMs, double toMs) {
            return okTimes.stream().filter(t -> t >= fromMs && t < toMs).count() / ((toMs - fromMs) / 1000);
        }

        double perSec(long n) {
            return n / (measureMs / 1000);
        }

        double goodput() {
            return perSec(ok);
        }

        double throughput() {
            return perSec(ok + late);
        }

        double percentile(List<Double> xs, double p) {
            if (xs.isEmpty()) return Double.NaN;
            List<Double> s = new ArrayList<>(xs);
            Collections.sort(s);
            return s.get(Math.min(s.size() - 1, (int) Math.floor(p * s.size())));
        }

        double p50() {
            return percentile(okLatency, 0.50);
        }

        double p99() {
            return percentile(okLatency, 0.99);
        }

        /** Fração do tempo de CPU gasto em respostas que chegaram depois do timeout. */
        double wastedPct() {
            return busyMs == 0 ? 0 : 100 * wastedMs / busyMs;
        }

        double refusedPct() {
            return arrivals == 0 ? 0 : 100.0 * (rejected + dropped) / arrivals;
        }
    }

    private record Event(double time, long seq, Runnable action) {
    }

    private final Config cfg;
    private final QueuePolicy queue;
    private final Random rng;
    private final PriorityQueue<Event> events = new PriorityQueue<>((a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private final Stats st = new Stats();
    private double now, lastArea;
    private long seq;
    private int busy;

    private OverloadSim(Config cfg) {
        this.cfg = cfg;
        this.queue = cfg.policy.get();
        this.rng = new Random(cfg.seed);
    }

    static Stats run(Config cfg) {
        return new OverloadSim(cfg).go();
    }

    private Stats go() {
        at(exp(1000 / cfg.rate), this::newArrival);
        while (!events.isEmpty() && events.peek().time <= cfg.durationMs) {
            Event e = events.poll();
            advance(e.time);
            e.action.run();
        }
        advance(cfg.durationMs);
        st.measureMs = cfg.durationMs - cfg.warmupMs;
        return st;
    }

    private boolean measuring() {
        return now >= cfg.warmupMs;
    }

    private void advance(double t) {
        if (t > cfg.warmupMs) {
            double from = Math.max(lastArea, cfg.warmupMs);
            st.inSystemArea += (queue.size() + busy) * (t - from);
            st.queueArea += queue.size() * (t - from);
        }
        lastArea = Math.max(lastArea, t);
        now = t;
    }

    private void newArrival() {
        Req r = new Req();
        r.arrival = now;
        r.deadline = now + cfg.timeoutMs;
        r.critical = rng.nextDouble() < cfg.criticalShare;
        if (measuring()) {
            st.firstAttempts++;
            if (r.critical) st.criticalOffered++; else st.bestOffered++;
        }
        attempt(r);
        double rate = now >= cfg.spikeFromMs && now < cfg.spikeToMs ? cfg.spikeRate : cfg.rate;
        at(now + exp(1000 / rate), this::newArrival);
    }

    private void attempt(Req r) {
        if (measuring()) st.arrivals++;
        r.enqueued = now;
        if (cfg.retryOnTimeout) at(r.deadline, () -> timeoutRetry(r));
        if (busy < cfg.workers && queue.size() == 0) {
            start(r);
        } else if (!queue.offer(r, now)) {
            if (measuring()) st.rejected++;
            retryOrGiveUp(r);
        }
    }

    /** O cliente desistiu desta tentativa sem resposta: manda outra (a antiga continua na fila). */
    private void timeoutRetry(Req r) {
        Req o = r.origin;
        boolean budgetOk = !cfg.retryBudget || st.retries < 0.1 * st.firstAttempts;
        if (o.done || o.attempt >= cfg.maxRetries || !budgetOk) return;
        o.attempt++;
        if (measuring()) st.retries++;
        Req n = new Req();
        n.origin = o;
        n.arrival = o.arrival;
        n.critical = o.critical;
        n.deadline = now + cfg.timeoutMs;
        attempt(n);
    }

    /** Recusada (503 rápido) ou descartada: o cliente pode tentar de novo, se tiver tentativas e tempo. */
    private void retryOrGiveUp(Req r) {
        boolean budgetOk = !cfg.retryBudget || st.retries < 0.1 * st.firstAttempts;
        if (!cfg.retryOnTimeout && r.attempt < cfg.maxRetries && budgetOk && now + 1 < r.deadline) {
            r.attempt++;
            if (measuring()) st.retries++;
            at(now + 1, () -> attempt(r));
        }
    }

    private void start(Req r) {
        busy++;
        double service = exp(cfg.meanServiceMs);
        double done = now + service;
        if (measuring()) {
            st.busyMs += service;
            if (done > r.deadline || r.origin.done) st.wastedMs += service;
            st.sojourn.add(now - r.enqueued);
        }
        at(done, () -> complete(r));
    }

    private void complete(Req r) {
        busy--;
        boolean timely = now <= r.deadline && !r.origin.done;
        if (timely) r.origin.done = true;           // vale mesmo no aquecimento: as retentativas olham isso
        if (measuring()) {
            if (timely) {
                st.ok++;
                st.okTimes.add(now);
                st.okLatency.add(now - r.arrival);
                if (r.critical) st.criticalOk++; else st.bestOk++;
            } else {
                st.late++;
            }
        }
        Req next = queue.poll(now, d -> {
            if (measuring()) st.dropped++;
            retryOrGiveUp(d);
        });
        if (next != null) start(next);
    }

    private void at(double t, Runnable r) {
        events.add(new Event(t, seq++, r));
    }

    private double exp(double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }
}
