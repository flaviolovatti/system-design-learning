package systemdesign.resilience.bulkhead;

import systemdesign.resilience.circuitbreaker.CircuitBreaker;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * O mesmo cenário de falha em cascata do exemplo 06, agora com três configurações:
 *
 *   SHARED              — /catalog e /pay dividem as 20 threads sem limite (o problema)
 *   BULKHEAD            — /pay pode ter no máximo 5 chamadas ao Payments ao mesmo tempo
 *   BULKHEAD_AND_BREAKER — bulkhead + o CircuitBreaker do exemplo 06
 *
 * Checkout: 20 threads + fila de 50. /catalog 40 req/s (~10 ms, local); /pay 20 req/s
 * (5 ms local + Payments ~50 ms, timeout 2 s). Payments trava entre t=10 s e t=40 s.
 * O bulkhead é um semáforo sem espera: com 5 chamadas em andamento, a 6ª é recusada na hora.
 */
final class BulkheadSimulation {

    enum Mode { SHARED, BULKHEAD, BULKHEAD_AND_BREAKER }

    static final double CATALOG_PER_SEC = 40, PAY_PER_SEC = 20;
    static final int THREADS = 20, QUEUE = 50, PAY_LIMIT = 5;
    static final long TIMEOUT_MS = 2000, OUTAGE_START = 10_000, OUTAGE_END = 40_000, DURATION = 60_000;
    static final long WINDOW_MS = 5000, PATIENCE_MS = 1000;

    /** Totais de uma fase (antes / durante / depois da falha), por instante de chegada. */
    static final class Phase {
        int catalogOk, catalogTotal, payOk, payFallback, payRejected, payError, paymentsCalls;
        final List<Double> catalogLatencies = new ArrayList<>();

        double catalogOkPct() {
            return catalogTotal == 0 ? 0 : 100.0 * catalogOk / catalogTotal;
        }

        double catalogP99() {
            double[] l = catalogLatencies.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            return l.length == 0 ? 0 : l[Math.min(l.length - 1, (int) (0.99 * l.length))];
        }
    }

    record Result(Mode mode, Phase before, Phase during, Phase after, int maxPayInFlight, int maxBusyThreads,
                  double[] catalogOkPerWindow, List<String> breakerEvents) {}

    private enum Kind { CATALOG, PAY }

    private enum Outcome { OK, FALLBACK, REJECTED, ERROR }

    private record Req(Kind kind, double arrivedAt) {}

    private record Ev(double t, boolean arrival, Req req, Outcome outcome, CircuitBreaker.Permit permit,
                      long callMs, boolean heldPaySlot) implements Comparable<Ev> {
        public int compareTo(Ev o) {
            return Double.compare(t, o.t);
        }
    }

    static Result run(Mode mode) {
        Random rng = new Random(2026);
        double[] clock = {0};
        List<String> breakerEvents = new ArrayList<>();
        CircuitBreaker breaker = mode == Mode.BULKHEAD_AND_BREAKER
                ? new CircuitBreaker("payments", new CircuitBreaker.Config(20, 10, 0.5, 1000, 5000, 3),
                    () -> (long) clock[0], breakerEvents::add)
                : null;

        Phase before = new Phase(), during = new Phase(), after = new Phase();
        int windows = (int) (DURATION / WINDOW_MS);
        int[] winOk = new int[windows], winTotal = new int[windows];
        int[] payInFlight = {0}, maxPayInFlight = {0}, busy = {0}, maxBusy = {0};
        Deque<Req> queue = new ArrayDeque<>();

        PriorityQueue<Ev> events = new PriorityQueue<>();
        events.add(new Ev(exp(rng, 1000 / CATALOG_PER_SEC), true, new Req(Kind.CATALOG, 0), null, null, 0, false));
        events.add(new Ev(exp(rng, 1000 / PAY_PER_SEC), true, new Req(Kind.PAY, 0), null, null, 0, false));

        while (!events.isEmpty()) {
            Ev e = events.poll();
            if (e.t() >= DURATION) break;
            clock[0] = e.t();

            if (e.arrival()) {
                Req req = new Req(e.req().kind(), e.t());
                double rate = req.kind() == Kind.CATALOG ? CATALOG_PER_SEC : PAY_PER_SEC;
                events.add(new Ev(e.t() + exp(rng, 1000 / rate), true, new Req(req.kind(), 0), null, null, 0, false));
                if (busy[0] < THREADS) {
                    busy[0]++;
                    events.add(start(req, e.t(), rng, mode, breaker, payInFlight, maxPayInFlight, phase(req, before, during, after)));
                } else if (queue.size() < QUEUE) {
                    queue.addLast(req);
                } else if (req.kind() == Kind.CATALOG) {               // 503: conta como /catalog falho
                    Phase p = phase(req, before, during, after);
                    p.catalogTotal++;
                    winTotal[(int) (req.arrivedAt() / WINDOW_MS)]++;
                } else {
                    phase(req, before, during, after).payRejected++;
                }
            } else {
                Req req = e.req();
                Phase p = phase(req, before, during, after);
                if (e.heldPaySlot()) payInFlight[0]--;                 // devolve a vaga do bulkhead
                if (e.permit() != null) {
                    if (e.outcome() == Outcome.OK) e.permit().onSuccess(e.callMs());
                    else e.permit().onFailure(e.callMs());
                }
                if (req.kind() == Kind.CATALOG) {
                    double lat = e.t() - req.arrivedAt();
                    boolean ok = lat <= PATIENCE_MS;
                    p.catalogTotal++;
                    p.catalogLatencies.add(lat);
                    if (ok) p.catalogOk++;
                    int w = (int) (req.arrivedAt() / WINDOW_MS);
                    winTotal[w]++;
                    if (ok) winOk[w]++;
                } else {
                    switch (e.outcome()) {
                        case OK -> p.payOk++;
                        case FALLBACK -> p.payFallback++;
                        case REJECTED -> p.payRejected++;
                        case ERROR -> p.payError++;
                    }
                }
                busy[0]--;
                if (!queue.isEmpty()) {
                    Req next = queue.pollFirst();
                    busy[0]++;
                    events.add(start(next, e.t(), rng, mode, breaker, payInFlight, maxPayInFlight, phase(next, before, during, after)));
                }
            }
            maxBusy[0] = Math.max(maxBusy[0], busy[0]);
        }

        double[] okPct = new double[windows];
        for (int i = 0; i < windows; i++) okPct[i] = winTotal[i] == 0 ? 0 : 100.0 * winOk[i] / winTotal[i];
        return new Result(mode, before, during, after, maxPayInFlight[0], maxBusy[0], okPct, breakerEvents);
    }

    /** Uma thread do Checkout começa a atender a requisição. */
    private static Ev start(Req req, double now, Random rng, Mode mode, CircuitBreaker breaker,
                            int[] payInFlight, int[] maxPayInFlight, Phase phase) {
        if (req.kind() == Kind.CATALOG) {
            return new Ev(now + exp(rng, 10), false, req, Outcome.OK, null, 0, false);
        }
        // 1. bulkhead (se houver): compartimento cheio → recusa imediata.
        //    Verificado ANTES do disjuntor para não gastar uma vaga de teste do HALF_OPEN, e a
        //    recusa não é informada ao disjuntor: ela não diz nada novo sobre a saúde do Payments.
        if (mode != Mode.SHARED && payInFlight[0] >= PAY_LIMIT) {
            return new Ev(now + 2, false, req, Outcome.REJECTED, null, 0, false);
        }
        // 2. disjuntor (se houver): aberto → fallback imediato
        CircuitBreaker.Permit permit = null;
        if (breaker != null) {
            permit = breaker.tryAcquire();
            if (permit == null) return new Ev(now + 5, false, req, Outcome.FALLBACK, null, 0, false);
        }
        payInFlight[0]++;
        maxPayInFlight[0] = Math.max(maxPayInFlight[0], payInFlight[0]);
        phase.paymentsCalls++;
        // 3. chamada ao Payments
        boolean outage = now >= OUTAGE_START && now < OUTAGE_END;
        long callMs = outage ? TIMEOUT_MS : Math.max(1, Math.min(TIMEOUT_MS, Math.round(exp(rng, 50))));
        Outcome outcome = !outage ? Outcome.OK : (breaker != null ? Outcome.FALLBACK : Outcome.ERROR);
        return new Ev(now + 5 + callMs, false, req, outcome, permit, callMs, true);
    }

    private static Phase phase(Req r, Phase before, Phase during, Phase after) {
        return r.arrivedAt() < OUTAGE_START ? before : r.arrivedAt() < OUTAGE_END ? during : after;
    }

    private static double exp(Random rng, double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }
}
