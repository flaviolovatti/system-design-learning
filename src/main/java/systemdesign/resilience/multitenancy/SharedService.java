package systemdesign.resilience.multitenancy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Um serviço compartilhado por vários tenants: W workers e uma política que decide qual requisição
 * da fila roda em seguida. Simulação de eventos discretos, determinística.
 *
 *  - FIFO: uma fila só, na ordem de chegada. Quem manda mais ocupa mais fila, e todos esperam atrás.
 *  - Round-robin por tenant (deficit round robin com quantum 1): uma fila por tenant e uma vez de cada.
 *    Um tenant que manda demais só aumenta a PRÓPRIA fila.
 *  - Ponderado (weighted fair queuing simplificado): na vez do tenant, ele leva até "peso" requisições.
 *
 * Opcionalmente, uma cota por tenant (token bucket na entrada, como no exemplo 01) recusa na hora
 * o que passa do contratado, em vez de deixar entrar na fila.
 */
final class SharedService {

    record Req(int tenant, double arrival, double service) {
    }

    /** Latências (ms) por tenant e recusas por tenant. */
    static final class Result {
        /** Por tenant: pares {chegada, latência} em ms. */
        final Map<Integer, List<double[]>> latency = new HashMap<>();
        final Map<Integer, Integer> rejected = new HashMap<>();
        final Map<Integer, Integer> served = new HashMap<>();

        double percentile(java.util.function.IntPredicate which, double p) {
            return percentile(which, p, 0, Double.MAX_VALUE);
        }

        /** Percentil das latências de quem chegou em [from, to). */
        double percentile(java.util.function.IntPredicate which, double p, double from, double to) {
            List<Double> all = new ArrayList<>();
            latency.forEach((t, l) -> { if (which.test(t)) for (double[] x : l) if (x[0] >= from && x[0] < to) all.add(x[1]); });
            if (all.isEmpty()) return Double.NaN;
            double[] a = all.stream().mapToDouble(Double::doubleValue).toArray();
            Arrays.sort(a);
            return a[Math.min(a.length - 1, (int) Math.floor(p * a.length))];
        }

        int rejectedOf(int t) {
            return rejected.getOrDefault(t, 0);
        }

        int servedOf(int t) {
            return served.getOrDefault(t, 0);
        }
    }

    interface Scheduler {
        void enqueue(Req r);

        Req next();

        boolean isEmpty();
    }

    static final class Fifo implements Scheduler {
        private final ArrayDeque<Req> q = new ArrayDeque<>();

        public void enqueue(Req r) {
            q.addLast(r);
        }

        public Req next() {
            return q.pollFirst();
        }

        public boolean isEmpty() {
            return q.isEmpty();
        }
    }

    /** Uma fila por tenant; percorre os tenants ativos em rodízio, levando até {@code weight(t)} de cada um por vez. */
    static final class FairQueue implements Scheduler {
        private final Map<Integer, ArrayDeque<Req>> queues = new HashMap<>();
        private final ArrayDeque<Integer> active = new ArrayDeque<>();
        private final java.util.function.IntUnaryOperator weight;
        private int current = -1, creditLeft;

        FairQueue(java.util.function.IntUnaryOperator weight) {
            this.weight = weight;
        }

        public void enqueue(Req r) {
            ArrayDeque<Req> q = queues.computeIfAbsent(r.tenant(), k -> new ArrayDeque<>());
            if (q.isEmpty() && r.tenant() != current) active.addLast(r.tenant());
            q.addLast(r);
        }

        public Req next() {
            while (true) {
                if (current < 0 || creditLeft == 0 || queues.get(current).isEmpty()) {
                    if (current >= 0 && !queues.get(current).isEmpty()) active.addLast(current);
                    Integer t = active.pollFirst();
                    if (t == null) { current = -1; return null; }
                    current = t;
                    creditLeft = weight.applyAsInt(t);
                }
                ArrayDeque<Req> q = queues.get(current);
                if (q.isEmpty()) { creditLeft = 0; continue; }
                creditLeft--;
                Req r = q.pollFirst();
                if (q.isEmpty()) { current = -1; creditLeft = 0; }
                return r;
            }
        }

        public boolean isEmpty() {
            if (current >= 0 && !queues.get(current).isEmpty()) return false;
            for (int t : active) if (!queues.get(t).isEmpty()) return false;
            return true;
        }
    }

    /** Cota por tenant: token bucket (taxa por segundo, rajada). Nulo = sem cota. */
    record Quota(double ratePerSec, double burst) {
    }

    static Result run(List<Req> reqs, int workers, Scheduler s, java.util.function.IntFunction<Quota> quotaOf) {
        Result res = new Result();
        PriorityQueue<double[]> busy = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));   // {fim, tenant, chegada}
        int free = workers, i = 0;
        Map<Integer, double[]> buckets = new HashMap<>();                                              // tenant → {tokens, último}
        double now;
        while (i < reqs.size() || !busy.isEmpty()) {
            double nextArrival = i < reqs.size() ? reqs.get(i).arrival() : Double.MAX_VALUE;
            double nextDone = busy.isEmpty() ? Double.MAX_VALUE : busy.peek()[0];
            if (nextDone <= nextArrival) {
                double[] d = busy.poll();
                now = d[0];
                free++;
                res.latency.computeIfAbsent((int) d[1], k -> new ArrayList<>()).add(new double[]{d[2], now - d[2]});
                res.served.merge((int) d[1], 1, Integer::sum);
            } else {
                Req r = reqs.get(i++);
                now = r.arrival();
                Quota q = quotaOf == null ? null : quotaOf.apply(r.tenant());
                if (q != null) {
                    double[] b = buckets.computeIfAbsent(r.tenant(), k -> new double[]{q.burst(), r.arrival()});
                    b[0] = Math.min(q.burst(), b[0] + (now - b[1]) / 1000.0 * q.ratePerSec());
                    b[1] = now;
                    if (b[0] < 1) { res.rejected.merge(r.tenant(), 1, Integer::sum); continue; }
                    b[0] -= 1;
                }
                s.enqueue(r);
            }
            while (free > 0 && !s.isEmpty()) {
                Req r = s.next();
                if (r == null) break;
                free--;
                busy.add(new double[]{now + r.service(), r.tenant(), r.arrival()});
            }
        }
        return res;
    }
}
