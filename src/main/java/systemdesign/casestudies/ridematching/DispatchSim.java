package systemdesign.casestudies.ridematching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Simulação de 1 hora de uma cidade, segundo a segundo: motoristas, pedidos e um despachante.
 *
 * Carga (premissa declarada): 600 motoristas; 18 pedidos por minuto, com um pico de 3× no centro
 * entre os minutos 20 e 40 (saída de um show, chuva). O passageiro desiste se ninguém for atribuído
 * em 10 minutos.
 *
 * Despachantes:
 *  - GULOSO_RETA:  cada pedido, na ordem de chegada, pega o motorista livre mais próximo em linha reta;
 *  - GULOSO_MALHA: o mesmo, mas escolhe entre os 15 mais próximos pelo tempo estimado na malha;
 *  - LOTE:         junta os pedidos de uma janela de alguns segundos e resolve a atribuição que
 *                  minimiza a soma dos tempos de chegada (algoritmo húngaro).
 *
 * Preço dinâmico (modelo declarado, não um algoritmo real de nenhuma empresa): a cada minuto, cada
 * zona de 2 km compara pedidos recentes com motoristas livres. O multiplicador sobe com a falta de
 * motoristas; parte dos passageiros desiste do preço; motoristas livres por perto vão para lá.
 * Com {@code surgeAttracts}, o preço alto também traz motoristas que estavam offline (premissa: (m − 1) × 4
 * motoristas novos por minuto na zona, até +25% da frota).
 */
final class DispatchSim {

    enum Mode { GULOSO_RETA, GULOSO_MALHA, LOTE }

    static final class Config {
        Mode mode = Mode.GULOSO_MALHA;
        int batchSeconds = 10;
        boolean surge, surgeRelocates = true, surgeAttracts;
        int drivers = 900;
        double basePerMin = 18, peakFactor = 3;
        int seconds = 3600;
        long seed = 7;
    }

    static final class Result {
        final List<Double> pickupSec = new ArrayList<>(), assignWaitSec = new ArrayList<>(), totalWaitSec = new ArrayList<>();
        final List<Double> centerTotalWait = new ArrayList<>(), peakTotalWait = new ArrayList<>(), offPeakTotalWait = new ArrayList<>();
        int requests, served, cancelled, priceDeclined, centerRequests, centerCancelled, driversAdded;
        long examined, searches;
        double maxSurge = 1;
        double meanPickupKmStraightPicked;

        double mean(List<Double> l) {
            return l.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        }

        double pct(List<Double> l, double p) {
            if (l.isEmpty()) return 0;
            double[] a = l.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            return a[Math.min(a.length - 1, (int) Math.ceil(p * a.length) - 1)];
        }
    }

    private static final class Request {
        final int id;
        final double x, y, dx, dy;
        final int at;
        final boolean center;

        Request(int id, double x, double y, double dx, double dy, int at, boolean center) {
            this.id = id; this.x = x; this.y = y; this.dx = dx; this.dy = dy; this.at = at; this.center = center;
        }
    }

    static final int ZONES = 10;            // zonas de 2 km para o preço dinâmico

    static Result run(Config c) {
        Random rnd = new Random(c.seed);                 // demanda: a mesma sequência de pedidos em todo modo
        Random move = new Random(c.seed + 1);            // movimento dos motoristas livres
        Random price = new Random(c.seed + 2);           // quem aceita o preço (não mexe na sequência de pedidos)
        Result r = new Result();
        int cap = (int) (c.drivers * 1.25);
        int n = c.drivers;
        double[] x = new double[cap], y = new double[cap];
        int[] busyUntil = new int[cap];
        double[] endX = new double[cap], endY = new double[cap];
        boolean[] idle = new boolean[cap];
        int[] idleCount = {0};
        GridIndex idx = new GridIndex(0.5);
        for (int i = 0; i < n; i++) {
            double[] p = City.demandPoint(rnd);
            x[i] = p[0]; y[i] = p[1]; idle[i] = true; idleCount[0]++;
            idx.update(i, x[i], y[i]);
        }
        List<Request> pending = new ArrayList<>();
        double[][] surge = new double[ZONES][ZONES];
        for (double[] row : surge) Arrays.fill(row, 1);
        int[][] recentDemand = new int[ZONES][ZONES];
        int reqId = 0;

        for (int t = 0; t < c.seconds; t++) {
            // 1. motoristas que terminaram a viagem ficam livres no destino
            for (int i = 0; i < n; i++) {
                if (!idle[i] && busyUntil[i] <= t) {
                    idle[i] = true; idleCount[0]++; x[i] = endX[i]; y[i] = endY[i];
                    idx.update(i, x[i], y[i]);
                }
            }
            // 2. livres andam um pouco a cada 4 s (ou vão para uma zona com preço alto)
            if (t % 4 == 0) {
                for (int i = 0; i < n; i++) {
                    if (!idle[i]) continue;
                    double step = City.KM_PER_MIN / 60 * 4;
                    double[] target = c.surge && c.surgeRelocates ? surgeTarget(surge, x[i], y[i]) : null;
                    if (target != null) {
                        double d = City.straight(x[i], y[i], target[0], target[1]);
                        if (d > step) { x[i] += (target[0] - x[i]) / d * step; y[i] += (target[1] - y[i]) / d * step; }
                    } else {
                        double a = move.nextDouble() * 2 * Math.PI;
                        double[] p = City.clamp(x[i] + Math.cos(a) * step * 0.3, y[i] + Math.sin(a) * step * 0.3);
                        x[i] = p[0]; y[i] = p[1];
                    }
                    idx.update(i, x[i], y[i]);
                }
            }
            // 3. novos pedidos (Poisson); no pico, a demanda extra vem do centro
            boolean peak = t >= 1200 && t < 2400;
            double lambda = c.basePerMin / 60.0;
            double extra = peak ? c.basePerMin * (c.peakFactor - 1) / 60.0 : 0;
            int arrivals = poisson(rnd, lambda) , extraArrivals = poisson(rnd, extra);
            for (int a = 0; a < arrivals + extraArrivals; a++) {
                double[] p = a < arrivals ? City.demandPoint(rnd) : City.clamp(7 + rnd.nextGaussian() * 1.0, 10 + rnd.nextGaussian() * 1.0);
                double[] d = City.demandPoint(rnd);
                boolean center = City.straight(p[0], p[1], 7, 10) <= 2.0;
                int zx = zone(p[0]), zy = zone(p[1]);
                recentDemand[zy][zx]++;
                if (c.surge && surge[zy][zx] > 1 && price.nextDouble() > Math.exp(-0.7 * (surge[zy][zx] - 1))) {
                    r.priceDeclined++;
                    continue;                                  // viu o preço e desistiu
                }
                r.requests++;
                if (center) r.centerRequests++;
                pending.add(new Request(reqId++, p[0], p[1], d[0], d[1], t, center));
            }
            // 4. desistências de quem esperou demais sem motorista
            for (var it = pending.iterator(); it.hasNext(); ) {
                Request q = it.next();
                if (t - q.at >= 600) { it.remove(); r.cancelled++; if (q.center) r.centerCancelled++; }
            }
            // 5. despacho
            boolean dispatchNow = c.mode != Mode.LOTE || t % c.batchSeconds == c.batchSeconds - 1;
            if (dispatchNow && !pending.isEmpty() && idleCount[0] > 0) {
                if (c.mode == Mode.LOTE) batch(pending, idx, idle, x, y, t, busyUntil, endX, endY, r, idleCount);
                else greedy(c.mode, pending, idx, idle, x, y, t, busyUntil, endX, endY, r, idleCount);
            }
            // 6. preço dinâmico, uma vez por minuto
            if (c.surge && t % 60 == 59) {
                int[][] idleZ = new int[ZONES][ZONES];
                for (int i = 0; i < n; i++) if (idle[i]) idleZ[zone(y[i])][zone(x[i])]++;
                int[][] pend = new int[ZONES][ZONES];
                for (Request q : pending) pend[zone(q.y)][zone(q.x)]++;
                for (int zy = 0; zy < ZONES; zy++) for (int zx = 0; zx < ZONES; zx++) {
                    double ratio = (recentDemand[zy][zx] + pend[zy][zx]) / Math.max(1.0, idleZ[zy][zx]);
                    surge[zy][zx] = Math.max(1, Math.min(3, 1 + 0.5 * (ratio - 1.5)));
                    r.maxSurge = Math.max(r.maxSurge, surge[zy][zx]);
                    recentDemand[zy][zx] = 0;
                    if (c.surgeAttracts && surge[zy][zx] > 1) {
                        int add = (int) Math.round((surge[zy][zx] - 1) * 4);
                        for (int a = 0; a < add && n < cap; a++, n++) {
                            x[n] = zx * 2 + move.nextDouble() * 2; y[n] = zy * 2 + move.nextDouble() * 2;
                            idle[n] = true; idleCount[0]++; idx.update(n, x[n], y[n]); r.driversAdded++;
                        }
                    }
                }
            }
        }
        r.examined = idx.examined;
        r.searches = idx.queries;
        return r;
    }

    private static void assign(int d, Request q, int t, double[] x, double[] y, boolean[] idle, GridIndex idx,
                               int[] busyUntil, double[] endX, double[] endY, Result r, int[] idleCount) {
        idleCount[0]--;
        double pickup = City.roadSeconds(x[d], y[d], q.x, q.y);
        double trip = City.roadSeconds(q.x, q.y, q.dx, q.dy);
        idle[d] = false;
        idx.remove(d);
        busyUntil[d] = (int) Math.ceil(t + pickup + trip);
        endX[d] = q.dx; endY[d] = q.dy;
        r.served++;
        r.pickupSec.add(pickup);
        r.assignWaitSec.add((double) (t - q.at));
        r.totalWaitSec.add(t - q.at + pickup);
        if (q.center) r.centerTotalWait.add(t - q.at + pickup);
        (q.at >= 1200 && q.at < 2400 ? r.peakTotalWait : r.offPeakTotalWait).add(t - q.at + pickup);
    }

    private static void greedy(Mode mode, List<Request> pending, GridIndex idx, boolean[] idle, double[] x, double[] y, int t,
                               int[] busyUntil, double[] endX, double[] endY, Result r, int[] idleCount) {
        for (var it = pending.iterator(); it.hasNext(); ) {
            Request q = it.next();
            int k = mode == Mode.GULOSO_RETA ? 1 : 15;
            List<Integer> cand = idx.nearest(q.x, q.y, k, 8, i -> idle[i]);
            if (cand.isEmpty()) continue;
            int best = cand.get(0);
            if (mode == Mode.GULOSO_MALHA) {
                double bt = Double.MAX_VALUE;
                for (int d : cand) {
                    double s = City.roadSeconds(x[d], y[d], q.x, q.y);
                    if (s < bt) { bt = s; best = d; }
                }
            }
            assign(best, q, t, x, y, idle, idx, busyUntil, endX, endY, r, idleCount);
            it.remove();
            if (idleCount[0] == 0) return;
        }
    }

    private static void batch(List<Request> pending, GridIndex idx, boolean[] idle, double[] x, double[] y, int t,
                              int[] busyUntil, double[] endX, double[] endY, Result r, int[] idleCount) {
        Set<Integer> drivers = new LinkedHashSet<>();
        for (Request q : pending) drivers.addAll(idx.nearest(q.x, q.y, 10, 8, i -> idle[i]));
        if (drivers.isEmpty()) return;
        List<Integer> ds = new ArrayList<>(drivers);
        // se há mais pedidos que motoristas, atende os mais antigos primeiro
        List<Request> qs = new ArrayList<>(pending.subList(0, Math.min(pending.size(), ds.size())));
        double BIG = 1e7;
        double[][] cost = new double[qs.size()][ds.size()];
        for (int i = 0; i < qs.size(); i++) {
            for (int j = 0; j < ds.size(); j++) {
                int d = ds.get(j);
                double straight = City.straight(x[d], y[d], qs.get(i).x, qs.get(i).y);
                cost[i][j] = straight > 8 ? BIG : City.roadSeconds(x[d], y[d], qs.get(i).x, qs.get(i).y);
            }
        }
        int[] a = Hungarian.solve(cost);
        for (int i = 0; i < qs.size(); i++) {
            if (cost[i][a[i]] >= BIG) continue;              // sem motorista razoável: espera a próxima janela
            assign(ds.get(a[i]), qs.get(i), t, x, y, idle, idx, busyUntil, endX, endY, r, idleCount);
            pending.remove(qs.get(i));
        }
    }

    private static double[] surgeTarget(double[][] surge, double x, double y) {
        int zx = zone(x), zy = zone(y);
        double here = surge[zy][zx], best = here + 0.3;
        double[] target = null;
        for (int dy = -2; dy <= 2; dy++) for (int dx = -2; dx <= 2; dx++) {
            int ax = zx + dx, ay = zy + dy;
            if (ax < 0 || ay < 0 || ax >= ZONES || ay >= ZONES) continue;
            if (surge[ay][ax] > best) { best = surge[ay][ax]; target = new double[]{ax * 2 + 1, ay * 2 + 1}; }
        }
        return target;
    }

    static int zone(double v) {
        return Math.min(ZONES - 1, (int) (v / (City.SIZE / ZONES)));
    }

    private static int poisson(Random rnd, double lambda) {
        if (lambda <= 0) return 0;
        double l = Math.exp(-lambda), p = 1;
        int k = 0;
        do { k++; p *= rnd.nextDouble(); } while (p > l);
        return k - 1;
    }
}
