package systemdesign.traffic.taillatency;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Simulação de eventos discretos de um pool de réplicas que atendem a mesma partição.
 *
 * Cada servidor tem um único worker e uma fila FIFO. O tempo de serviço é lognormal (mediana de 1 ms,
 * com alguma variação), e de tempos em tempos o servidor PAUSA (GC, compactação, vizinho barulhento):
 * durante a pausa ele não termina nem começa nada. Quase toda a cauda vem daí: quem chega num servidor
 * pausado, ou atrás de quem chegou, espera.
 *
 * Políticas de envio (a mesma carga, os mesmos servidores):
 *  - RANDOM: uma réplica aleatória.
 *  - P2C: a menos ocupada entre duas sorteadas (exemplo 05).
 *  - HEDGE: manda para uma réplica; se não respondeu em {@code hedgeDelayMs}, manda uma cópia para outra.
 *    A primeira resposta vale; a outra cópia é cancelada (sai da fila ou é interrompida).
 *  - TIED: manda para duas réplicas ao mesmo tempo, cada uma sabendo da outra. Quando uma COMEÇA a
 *    executar, avisa a outra para tirar a cópia da fila. Só há trabalho dobrado se as duas começarem
 *    antes de o aviso chegar.
 */
final class ServerPool {

    enum Policy { RANDOM, P2C, HEDGE, TIED }

    static final class Config {
        int servers = 10;
        double utilization = 0.5;          // fração da capacidade que a carga original ocupa
        double medianServiceMs = 1.0;
        double sigma = 0.6;                // dispersão do lognormal
        double pauseEveryMs = 2000;        // intervalo médio entre pausas de um servidor
        double pauseMs = 30;               // duração de cada pausa
        Policy policy = Policy.RANDOM;
        double hedgeDelayMs = 5;
        double hedgeBudget = 1.0;          // fração máxima de requisições que podem ganhar cópia
        double cancelDelayMs = 0.05;       // tempo do aviso entre réplicas (tied) ou do cancelamento
        boolean cancelLosers = true;       // hedge: cancelar a cópia que perdeu (false = ela roda até o fim)
        int requests = 200_000;
        long seed = 1;
    }

    static final class Result {
        double[] latencies;                // por requisição, ordenadas
        double baseWork, wastedWork;       // ms de serviço da carga original × gasto em cópias que perderam
        long copiesSent, copiesWasted;
        double measuredUtilization;

        double pct(double p) {
            return Stats.pct(latencies, p);
        }

        /** Trabalho jogado fora (cópias que perderam), relativo ao trabalho da carga original. */
        double extraLoad() {
            return wastedWork / baseWork;
        }

        double copiesPct() {
            return 100.0 * copiesSent / latencies.length;
        }
    }

    // ---------- estado da simulação ----------

    private record Event(double time, long seq, int type, int server, Job job, long version) {
    }

    private static final int ARRIVAL = 0, DONE = 1, PAUSE_START = 2, PAUSE_END = 3, HEDGE = 4, CANCEL = 5;

    private static final class Req {
        double arrival, finished = -1;
        final List<Job> copies = new ArrayList<>(2);
    }

    private static final class Job {
        final Req req;
        final double service;
        int server = -1;
        boolean started, finished, cancelled;
        double startedAt, pausedMs;      // pausedMs: tempo congelado enquanto rodava
        Job sibling;

        Job(Req req, double service) {
            this.req = req;
            this.service = service;
        }
    }

    private static final class Server {
        final ArrayDeque<Job> queue = new ArrayDeque<>();
        Job running;
        double runningDoneAt;
        long version;                      // invalida eventos DONE antigos
        boolean paused;
        double busyMs;
    }

    private final Config cfg;
    private final Random rnd;
    private final PriorityQueue<Event> events = new PriorityQueue<>((a, b) -> a.time != b.time ? Double.compare(a.time, b.time) : Long.compare(a.seq, b.seq));
    private final Server[] servers;
    private final List<Req> reqs = new ArrayList<>();
    private double now, baseWork, totalWork, wastedWork;
    private long seq, copiesSent, copiesWasted, hedgesSent;
    private final double meanService;

    private ServerPool(Config cfg) {
        this.cfg = cfg;
        this.rnd = new Random(cfg.seed);
        this.servers = new Server[cfg.servers];
        for (int i = 0; i < cfg.servers; i++) servers[i] = new Server();
        this.meanService = cfg.medianServiceMs * Math.exp(cfg.sigma * cfg.sigma / 2);
    }

    static Result run(Config cfg) {
        return new ServerPool(cfg).simulate();
    }

    private Result simulate() {
        double lambda = cfg.utilization * cfg.servers / meanService;     // requisições por ms
        double t = 0;
        for (int i = 0; i < cfg.requests; i++) {
            t += exp(1 / lambda);
            push(t, ARRIVAL, -1, null, 0);
        }
        double horizon = t;
        for (int s = 0; s < cfg.servers; s++) push(exp(cfg.pauseEveryMs), PAUSE_START, s, null, 0);
        while (!events.isEmpty()) {
            Event e = events.poll();
            now = e.time;
            switch (e.type) {
                case ARRIVAL -> arrive();
                case DONE -> done(e);
                case PAUSE_START -> {
                    if (now > horizon + 10_000) break;                    // fim: sem novas pausas
                    pauseStart(e.server);
                }
                case PAUSE_END -> pauseEnd(e.server);
                case HEDGE -> hedge(e.job.req);
                case CANCEL -> cancel(e.job);
                default -> throw new IllegalStateException();
            }
        }
        Result r = new Result();
        r.latencies = reqs.stream().mapToDouble(q -> q.finished - q.arrival).sorted().toArray();
        r.baseWork = baseWork;
        r.wastedWork = wastedWork;
        r.copiesSent = copiesSent;
        r.copiesWasted = copiesWasted;
        double busy = 0;
        for (Server s : servers) busy += s.busyMs;
        r.measuredUtilization = busy / (cfg.servers * horizon);
        return r;
    }

    // ---------- eventos ----------

    private void arrive() {
        Req q = new Req();
        q.arrival = now;
        reqs.add(q);
        double service = serviceTime();
        baseWork += service;
        switch (cfg.policy) {
            case RANDOM -> send(new Job(q, service), rnd.nextInt(cfg.servers));
            case P2C -> {
                int a = rnd.nextInt(cfg.servers), b = other(a);
                send(new Job(q, service), load(a) <= load(b) ? a : b);
            }
            case HEDGE -> {
                send(new Job(q, service), rnd.nextInt(cfg.servers));
                push(now + cfg.hedgeDelayMs, HEDGE, -1, q.copies.get(0), 0);
            }
            case TIED -> {
                int a = rnd.nextInt(cfg.servers), b = other(a);
                Job j1 = new Job(q, service), j2 = new Job(q, serviceTime());
                j1.sibling = j2;
                j2.sibling = j1;
                send(j1, a);
                send(j2, b);
                copiesSent++;
            }
        }
    }

    private void hedge(Req q) {
        if (q.finished >= 0) return;
        if (hedgesSent >= cfg.hedgeBudget * reqs.size()) return;            // orçamento esgotado
        hedgesSent++;
        copiesSent++;
        Job first = q.copies.get(0);
        send(new Job(q, serviceTime()), other(first.server));
    }

    private void send(Job j, int s) {
        j.server = s;
        j.req.copies.add(j);
        servers[s].queue.addLast(j);
        tryStart(s);
    }

    private void tryStart(int s) {
        Server sv = servers[s];
        if (sv.paused || sv.running != null) return;
        Job j;
        do {
            j = sv.queue.pollFirst();
        } while (j != null && (j.cancelled || (cfg.cancelLosers && j.req.finished >= 0)));
        if (j == null) return;
        j.started = true;
        j.startedAt = now;
        sv.running = j;
        sv.runningDoneAt = now + j.service;
        sv.version++;
        push(sv.runningDoneAt, DONE, s, j, sv.version);
        if (cfg.policy == Policy.TIED && j.sibling != null) push(now + cfg.cancelDelayMs, CANCEL, -1, j.sibling, 0);
    }

    private void done(Event e) {
        Server sv = servers[e.server];
        if (e.version != sv.version || sv.running != e.job) return;        // evento velho (pausa ou cancelamento)
        Job j = e.job;
        sv.running = null;
        sv.busyMs += j.service;
        totalWork += j.service;
        j.finished = true;
        if (j.req.finished < 0) {
            j.req.finished = now;
            if (cfg.cancelLosers) {
                for (Job other : j.req.copies) {
                    if (other != j && !other.finished) push(now + cfg.cancelDelayMs, CANCEL, -1, other, 0);
                }
            }
        } else {
            copiesWasted++;                                                   // terminou depois: trabalho jogado fora
            wastedWork += j.service;
        }
        tryStart(e.server);
    }

    /** Tira a cópia da fila; se já estiver rodando e a requisição já respondeu, interrompe. */
    private void cancel(Job j) {
        if (j.finished || j.cancelled) return;
        if (!j.started) {
            j.cancelled = true;
            return;
        }
        if (j.req.finished < 0) return;                                       // tied: ainda é a única chance
        Server sv = servers[j.server];
        if (sv.running == j) {
            double used = Math.max(0, Math.min(j.service, now - j.startedAt - j.pausedMs));   // só o serviço executado
            sv.busyMs += used;
            totalWork += used;
            wastedWork += used;
            copiesWasted++;
            j.cancelled = true;
            sv.running = null;
            sv.version++;
            tryStart(j.server);
        }
    }

    private void pauseStart(int s) {
        Server sv = servers[s];
        sv.paused = true;
        if (sv.running != null) {                                             // o trabalho em curso congela junto
            sv.runningDoneAt += cfg.pauseMs;
            sv.running.pausedMs += cfg.pauseMs;
            sv.version++;
            push(sv.runningDoneAt, DONE, s, sv.running, sv.version);
        }
        push(now + cfg.pauseMs, PAUSE_END, s, null, 0);
    }

    private void pauseEnd(int s) {
        servers[s].paused = false;
        tryStart(s);
        push(now + exp(cfg.pauseEveryMs), PAUSE_START, s, null, 0);
    }

    // ---------- utilitários ----------

    private int load(int s) {
        return servers[s].queue.size() + (servers[s].running != null ? 1 : 0);
    }

    private int other(int a) {
        int b = rnd.nextInt(cfg.servers - 1);
        return b >= a ? b + 1 : b;
    }

    private double serviceTime() {
        return cfg.medianServiceMs * Math.exp(cfg.sigma * rnd.nextGaussian());
    }

    private double exp(double mean) {
        return -mean * Math.log(1 - rnd.nextDouble());
    }

    private void push(double t, int type, int server, Job job, long version) {
        events.add(new Event(t, seq++, type, server, job, version));
    }
}
