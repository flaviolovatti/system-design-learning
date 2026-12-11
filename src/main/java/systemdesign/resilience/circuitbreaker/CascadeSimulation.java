package systemdesign.resilience.circuitbreaker;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Simula FALHA EM CASCATA, o problema que o circuit breaker resolve.
 *
 * Serviço "Checkout" com um pool de 20 threads e fila de 50, atendendo dois endpoints:
 *   - /catalog: só lógica local, ~10 ms. NÃO depende de ninguém.
 *   - /pay:     5 ms local + uma chamada ao serviço "Payments" (~50 ms normalmente).
 *
 * Entre t=10 s e t=40 s, o Payments trava: toda chamada fica pendurada até o timeout de 2 s.
 *
 * Sem circuit breaker, cada /pay segura uma thread por 2 s. A 20 req/s, isso exige 40 threads,
 * o dobro do pool. As threads acabam, a fila enche, e o /catalog, que não tem NADA a ver com
 * pagamentos, passa a esperar na fila ou a ser rejeitado. Uma dependência derrubou o serviço inteiro.
 *
 * Com circuit breaker, depois de algumas falhas o disjuntor abre, o /pay responde na hora com
 * um fallback ("pagamento será processado em instantes") e as threads ficam livres.
 */
final class CascadeSimulation {

    static final double CATALOG_PER_SEC = 40, PAY_PER_SEC = 20;
    static final int THREADS = 20, QUEUE = 50;
    static final long TIMEOUT_MS = 2000, OUTAGE_START = 10_000, OUTAGE_END = 40_000, DURATION = 60_000;
    static final long WINDOW_MS = 5000, CLIENT_PATIENCE_MS = 1000;

    record WindowStats(long start, int catalogOk, int catalogTotal, double catalogP99, int payOk, int payFallback,
                       int payError, int rejected, int maxBusy, int paymentsCalls, String breakerState) {}

    record Result(List<WindowStats> windows, int paymentsCallsDuringOutage, int catalogOkDuringOutage,
                  int catalogTotalDuringOutage) {}

    private enum Kind { CATALOG, PAY }

    private enum Outcome { OK, FALLBACK, ERROR }

    private record Req(Kind kind, double arrivedAt) {}

    private record Ev(double t, int type, Req req, Outcome outcome, CircuitBreaker.Permit permit, long callMs)
            implements Comparable<Ev> {
        static final int ARRIVE = 0, FINISH = 1;

        public int compareTo(Ev o) {
            return Double.compare(t, o.t);
        }
    }

    static Result run(boolean withBreaker, Consumer<String> breakerEvents) {
        Random rng = new Random(2026);
        double[] clock = {0};
        CircuitBreaker breaker = withBreaker
                ? new CircuitBreaker("payments",
                    new CircuitBreaker.Config(20, 10, 0.5, 1000, 5000, 3),
                    () -> (long) clock[0], breakerEvents)
                : null;

        int windows = (int) (DURATION / WINDOW_MS);
        int[] catOk = new int[windows], catTotal = new int[windows], payOk = new int[windows],
                payFb = new int[windows], payErr = new int[windows], rejected = new int[windows],
                maxBusy = new int[windows], calls = new int[windows];
        List<List<Double>> catLat = new ArrayList<>();
        String[] state = new String[windows];
        for (int i = 0; i < windows; i++) catLat.add(new ArrayList<>());

        PriorityQueue<Ev> events = new PriorityQueue<>();
        events.add(new Ev(exp(rng, 1000 / CATALOG_PER_SEC), Ev.ARRIVE, new Req(Kind.CATALOG, 0), null, null, 0));
        events.add(new Ev(exp(rng, 1000 / PAY_PER_SEC), Ev.ARRIVE, new Req(Kind.PAY, 0), null, null, 0));
        Deque<Req> queue = new ArrayDeque<>();
        int[] busy = {0};
        int callsDuringOutage = 0, catOkOutage = 0, catTotalOutage = 0;

        while (!events.isEmpty()) {
            Ev e = events.poll();
            if (e.t() >= DURATION) break;
            clock[0] = e.t();
            int w = (int) (e.t() / WINDOW_MS);

            if (e.type() == Ev.ARRIVE) {
                Req req = new Req(e.req().kind(), e.t());
                double rate = req.kind() == Kind.CATALOG ? CATALOG_PER_SEC : PAY_PER_SEC;
                events.add(new Ev(e.t() + exp(rng, 1000 / rate), Ev.ARRIVE, new Req(req.kind(), 0), null, null, 0));

                if (busy[0] < THREADS) {
                    Ev fin = start(req, e.t(), rng, breaker);
                    if (fin.callMs() > 0) { calls[w]++; if (inOutage(e.t())) callsDuringOutage++; }
                    events.add(fin);
                    busy[0]++;
                } else if (queue.size() < QUEUE) {
                    queue.addLast(req);
                } else {
                    rejected[w]++;                                    // 503: pool e fila cheios
                    if (req.kind() == Kind.CATALOG) {
                        catTotal[w]++;
                        if (inOutage(e.t())) catTotalOutage++;
                    }
                }
            } else {
                Req req = e.req();
                if (e.permit() != null) {                             // informa o resultado ao disjuntor
                    if (e.outcome() == Outcome.OK) e.permit().onSuccess(e.callMs());
                    else e.permit().onFailure(e.callMs());
                }
                if (req.kind() == Kind.CATALOG) {
                    double latency = e.t() - req.arrivedAt();
                    catTotal[w]++;
                    catLat.get(w).add(latency);
                    boolean ok = latency <= CLIENT_PATIENCE_MS;       // o usuário desiste depois de 1 s
                    if (ok) catOk[w]++;
                    if (inOutage(req.arrivedAt())) { catTotalOutage++; if (ok) catOkOutage++; }
                } else {
                    switch (e.outcome()) {
                        case OK -> payOk[w]++;
                        case FALLBACK -> payFb[w]++;
                        case ERROR -> payErr[w]++;
                    }
                }
                busy[0]--;
                if (!queue.isEmpty()) {                                // a thread livre pega o próximo da fila
                    Ev fin = start(queue.pollFirst(), e.t(), rng, breaker);
                    if (fin.callMs() > 0) { calls[w]++; if (inOutage(e.t())) callsDuringOutage++; }
                    events.add(fin);
                    busy[0]++;
                }
            }
            maxBusy[w] = Math.max(maxBusy[w], busy[0]);
            if (breaker != null) state[w] = breaker.state().name();
        }

        List<WindowStats> out = new ArrayList<>();
        for (int i = 0; i < windows; i++) {
            double[] l = catLat.get(i).stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double p99 = l.length == 0 ? 0 : l[Math.min(l.length - 1, (int) (0.99 * l.length))];
            out.add(new WindowStats(i * WINDOW_MS, catOk[i], catTotal[i], p99, payOk[i], payFb[i], payErr[i],
                    rejected[i], maxBusy[i], calls[i], state[i] == null ? "—" : state[i]));
        }
        return new Result(out, callsDuringOutage, catOkOutage, catTotalOutage);
    }

    /** Uma thread começa a atender a requisição; devolve o evento de término. */
    private static Ev start(Req req, double now, Random rng, CircuitBreaker breaker) {
        if (req.kind() == Kind.CATALOG) {
            return new Ev(now + exp(rng, 10), Ev.FINISH, req, Outcome.OK, null, 0);
        }
        CircuitBreaker.Permit permit = null;
        if (breaker != null) {
            permit = breaker.tryAcquire();
            if (permit == null) {                                     // disjuntor aberto: falha rápida + fallback
                return new Ev(now + 5, Ev.FINISH, req, Outcome.FALLBACK, null, 0);
            }
        }
        long callMs;
        boolean callOk;
        if (inOutage(now)) {
            callMs = TIMEOUT_MS;                                      // pendurado até o timeout
            callOk = false;
        } else {
            callMs = Math.max(1, Math.min(TIMEOUT_MS, Math.round(exp(rng, 50))));
            callOk = true;
        }
        // Com breaker, o cliente recebe fallback depois do timeout; sem breaker, recebe erro 500.
        // O disjuntor é informado no término: OK → onSuccess, qualquer outro → onFailure.
        Outcome outcome = callOk ? Outcome.OK : (breaker != null ? Outcome.FALLBACK : Outcome.ERROR);
        return new Ev(now + 5 + callMs, Ev.FINISH, req, outcome, permit, callMs);
    }

    private static boolean inOutage(double t) {
        return t >= OUTAGE_START && t < OUTAGE_END;
    }

    private static double exp(Random rng, double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }

}
