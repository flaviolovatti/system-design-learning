package systemdesign.traffic.connectionpool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Simulação de eventos discretos de uma aplicação falando com um banco.
 *
 * Premissas (declaradas, não medidas num banco real):
 *  - RTT aplicação ↔ banco de {@code rttMs} (mesma zona).
 *  - Abrir conexão custa {@code setupRtts} idas e voltas (TCP + TLS + startup/autenticação do banco)
 *    e {@code setupCpuMs} de CPU no banco (criar o processo/backend, autenticar, aquecer caches).
 *  - Cada consulta usa {@code queryMs} de CPU no banco e 1 RTT.
 *  - O banco tem {@code cores} núcleos. Com A consultas ativas acima dos núcleos, cada uma recebe C/A de um
 *    núcleo e o trabalho total ainda fica (1 + alpha·(A−C)/C) vezes mais caro (troca de contexto, locks,
 *    cache de CPU). É um modelo simples, só para mostrar a forma da curva.
 *  - Sem pool, o banco recusa acima de {@code maxConnections} conexões simultâneas.
 */
final class PoolSim {

    static final class Config {
        double lambdaPerSec = 500, durationMs = 60_000;
        int poolSize = 20;                 // -1 = sem pool (abre e fecha a cada requisição)
        int cores = 8;
        double queryMs = 2, setupCpuMs = 3, rttMs = 0.5, setupRtts = 4, alpha = 0.1;
        int maxConnections = 100;
        double leakProb = 0;               // chance de a conexão não voltar ao pool
        double acquireTimeoutMs = 1_000;
        long seed = 1;

        Config copy() {
            Config c = new Config();
            c.lambdaPerSec = lambdaPerSec; c.durationMs = durationMs; c.poolSize = poolSize; c.cores = cores;
            c.queryMs = queryMs; c.setupCpuMs = setupCpuMs; c.rttMs = rttMs; c.setupRtts = setupRtts; c.alpha = alpha;
            c.maxConnections = maxConnections; c.leakProb = leakProb; c.acquireTimeoutMs = acquireTimeoutMs; c.seed = seed;
            return c;
        }
    }

    static final class Result {
        long completed, timedOut, refused, newConnections, leaked;
        double[] latencies;                // ms, só das concluídas
        double[] waits;                    // ms esperando uma conexão (só com pool)
        double busyCoreMs;                 // integral de núcleos ocupados
        int maxActive, maxWaiting;
        double exhaustedAtMs = -1;         // quando o pool ficou com 0 conexões (vazamento)
        double durationMs, endMs;

        double throughput() { return completed / (durationMs / 1000); }
        double p(double q) { return pct(latencies, q); }
        double waitP(double q) { return pct(waits, q); }
        double cpu(int cores) { return busyCoreMs / (Math.max(durationMs, endMs) * cores); }

        static double pct(double[] a, double q) {
            if (a.length == 0) return Double.NaN;
            return a[Math.min(a.length - 1, (int) Math.floor(q * a.length))];
        }
    }

    private static final class Job {
        final double arrival; double remaining; double acquiredAt = -1; boolean waiting, done;
        Job(double arrival) { this.arrival = arrival; }
    }

    private record Ev(double t, int type, Job job) { }   // 0 = vai para CPU, 1 = fim, 2 = timeout de espera

    static Result run(Config c) {
        Random rnd = new Random(c.seed);
        PriorityQueue<Ev> pq = new PriorityQueue<>((a, b) -> Double.compare(a.t, b.t));
        List<Job> cpu = new ArrayList<>();
        ArrayDeque<Job> waiters = new ArrayDeque<>();
        List<Double> lat = new ArrayList<>(), waits = new ArrayList<>();
        Result r = new Result();
        r.durationMs = c.durationMs;
        int free = Math.max(0, c.poolSize), poolAlive = Math.max(0, c.poolSize), openConns = 0;
        int waitingNow = 0;
        double now = 0, nextArrival = exp(rnd, c.lambdaPerSec);
        boolean pooled = c.poolSize > 0;

        while (true) {
            int a = cpu.size();
            double speed = a == 0 ? 0 : speed(a, c);
            double tCpu = Double.POSITIVE_INFINITY;
            Job first = null;
            for (Job j : cpu) {
                double t = now + j.remaining / speed;
                if (t < tCpu) { tCpu = t; first = j; }
            }
            double tEv = pq.isEmpty() ? Double.POSITIVE_INFINITY : pq.peek().t;
            double tArr = nextArrival <= c.durationMs ? nextArrival : Double.POSITIVE_INFINITY;
            double t = Math.min(tCpu, Math.min(tEv, tArr));
            if (t == Double.POSITIVE_INFINITY) break;
            double dt = t - now;
            if (a > 0) {
                for (Job j : cpu) j.remaining -= speed * dt;
                r.busyCoreMs += Math.min(a, c.cores) * dt;
            }
            now = t;

            if (t == tArr) {
                nextArrival = now + exp(rnd, c.lambdaPerSec);
                Job j = new Job(now);
                if (pooled) {
                    if (free > 0) { free--; start(j, now, c, pq); waits.add(0.0); }
                    else { j.waiting = true; waiters.add(j); waitingNow++; r.maxWaiting = Math.max(r.maxWaiting, waitingNow); pq.add(new Ev(now + c.acquireTimeoutMs, 2, j)); }
                } else {
                    if (openConns >= c.maxConnections) { r.refused++; continue; }
                    openConns++; r.newConnections++;
                    j.remaining = c.setupCpuMs + c.queryMs;
                    pq.add(new Ev(now + c.setupRtts * c.rttMs + c.rttMs / 2, 0, j));
                }
            } else if (t == tCpu) {
                cpu.remove(first);
                first.remaining = 0;
                pq.add(new Ev(now + c.rttMs / 2, 1, first));
            } else {
                Ev e = pq.poll();
                if (e.type == 0) { cpu.add(e.job); }
                else if (e.type == 1) {
                    lat.add(now - e.job.arrival);
                    r.completed++;
                    if (pooled) {
                        if (c.leakProb > 0 && rnd.nextDouble() < c.leakProb) {
                            r.leaked++; poolAlive--;
                            if (poolAlive == 0 && r.exhaustedAtMs < 0) r.exhaustedAtMs = now;
                        } else {
                            Job w = null;
                            while (!waiters.isEmpty() && w == null) { Job x = waiters.poll(); if (x.waiting) w = x; }
                            if (w != null) { w.waiting = false; waitingNow--; waits.add(now - w.arrival); start(w, now, c, pq); }
                            else free++;
                        }
                    } else openConns--;
                } else if (e.job.waiting) {
                    e.job.waiting = false; waitingNow--; r.timedOut++;
                }
            }
            r.maxActive = Math.max(r.maxActive, cpu.size());
        }
        r.endMs = now;
        r.latencies = lat.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        r.waits = waits.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        return r;
    }

    private static void start(Job j, double now, Config c, PriorityQueue<Ev> pq) {
        j.acquiredAt = now;
        j.remaining = c.queryMs;
        pq.add(new Ev(now + c.rttMs / 2, 0, j));
    }

    /** Trabalho de CPU por ms que cada consulta ativa recebe. */
    static double speed(int a, Config c) {
        if (a <= c.cores) return 1.0;
        return (c.cores / (double) a) / (1 + c.alpha * (a - c.cores) / (double) c.cores);
    }

    private static double exp(Random rnd, double perSec) {
        return -Math.log(1 - rnd.nextDouble()) / (perSec / 1000.0);
    }

    static String fmt(double[] a) { return Arrays.toString(a); }
}
