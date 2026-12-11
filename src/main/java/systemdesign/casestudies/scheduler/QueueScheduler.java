package systemdesign.casestudies.scheduler;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * O desenho que escala: uma tabela de "próximos disparos" particionada em shards, e workers que reivindicam
 * disparos vencidos com um UPDATE condicional e um lease.
 *
 *   UPDATE disparos SET estado='RODANDO', dono=:w, lease_ate=now()+:lease
 *    WHERE id=:id AND (estado='PENDENTE' OR (estado='RODANDO' AND lease_ate &lt; now()))
 *
 * O job aplica o efeito (manda o e-mail, cobra a fatura) no meio da execução e só no fim marca o disparo
 * como feito. Só um worker ganha cada disparo (exemplo 42). Se o worker cai no meio, o lease vence e outro worker
 * reivindica de novo: at-least-once. O job pode rodar duas vezes; a idempotência por (job, horário)
 * faz o efeito acontecer uma vez só. Com heartbeat, o worker renova o lease enquanto roda, para um job
 * longo não ser roubado por outro worker.
 *
 * Cada worker cuida de alguns shards. Se um worker some por {@code detectDownMs}, os shards dele são
 * redistribuídos entre os vivos.
 */
final class QueueScheduler {

    enum State { PENDING, RUNNING, DONE }

    static final class Fire {
        final int job;
        final long at;
        final int shard;
        final long durationMs;
        State state = State.PENDING;
        int owner = -1;
        long leaseUntil;
        int attempts;

        Fire(int job, long at, int shard, long durationMs) {
            this.job = job;
            this.at = at;
            this.shard = shard;
            this.durationMs = durationMs;
        }
    }

    private static final class Worker {
        final int id;
        boolean up = true;
        long downSince = -1;
        int busy;

        Worker(int id) {
            this.id = id;
        }
    }

    final EventLoop loop = new EventLoop();
    final Runs runs;
    private final int shards;
    private final long leaseMs;
    private final boolean heartbeat;
    private final int slotsPerWorker;
    private final long detectDownMs = 10_000, pollMs = 1_000;
    private final List<Worker> workers = new ArrayList<>();
    private final int[] shardOwner;
    private final List<PriorityQueue<Fire>> future = new ArrayList<>();
    private final List<List<Fire>> active = new ArrayList<>();
    long reclaims, staleCompletions, heartbeats, claimsUpdate;
    /** Maior atraso extra até o disparo ser marcado como feito: (feito − agendado) − duração do job. */
    long maxExtraDelayMs;

    QueueScheduler(int workers, int shards, long leaseMs, boolean heartbeat, boolean idempotent, int slotsPerWorker) {
        this.shards = shards;
        this.leaseMs = leaseMs;
        this.heartbeat = heartbeat;
        this.slotsPerWorker = slotsPerWorker;
        this.runs = new Runs(idempotent);
        this.shardOwner = new int[shards];
        for (int i = 0; i < workers; i++) this.workers.add(new Worker(i));
        for (int s = 0; s < shards; s++) {
            shardOwner[s] = s % workers;
            future.add(new PriorityQueue<>((a, b) -> Long.compare(a.at, b.at)));
            active.add(new ArrayList<>());
        }
    }

    void add(int job, long at, long durationMs) {
        int shard = Math.floorMod(Integer.hashCode(job) * 0x9E3779B1, shards);
        future.get(shard).add(new Fire(job, at, shard, durationMs));
        runs.expect(job, at);
    }

    void crashWorker(int id, long at) {
        loop.at(at, () -> {
            Worker w = workers.get(id);
            w.up = false;
            w.downSince = at;
        });
    }

    void run(long until) {
        Random phase = new Random(5);
        for (Worker w : workers) loop.at(phase.nextInt((int) pollMs), () -> poll(w));
        loop.at(0, this::watchdog);
        loop.runUntil(until);
    }

    /** Detecta worker sumido e redistribui os shards dele. */
    private void watchdog() {
        List<Worker> alive = workers.stream().filter(w -> w.up).toList();
        for (int s = 0; s < shards; s++) {
            Worker o = workers.get(shardOwner[s]);
            if (!o.up && loop.now - o.downSince >= detectDownMs && !alive.isEmpty()) shardOwner[s] = alive.get(s % alive.size()).id;
        }
        loop.after(1_000, this::watchdog);
    }

    private void poll(Worker w) {
        if (!w.up) return;
        long now = loop.now;
        for (int s = 0; s < shards; s++) {
            if (shardOwner[s] != w.id) continue;
            PriorityQueue<Fire> f = future.get(s);
            while (!f.isEmpty() && f.peek().at <= now) active.get(s).add(f.poll());
            Iterator<Fire> it = active.get(s).iterator();
            while (it.hasNext() && w.busy < slotsPerWorker) {
                Fire x = it.next();
                if (x.state == State.DONE) { it.remove(); continue; }
                boolean claimable = x.state == State.PENDING || (x.state == State.RUNNING && x.leaseUntil < now);
                if (claimable) claim(w, x);
            }
        }
        loop.after(pollMs, () -> poll(w));
    }

    /** O UPDATE condicional: só passa se o disparo estiver pendente ou com o lease vencido. */
    private void claim(Worker w, Fire x) {
        claimsUpdate++;
        if (x.state == State.RUNNING) reclaims++;
        x.state = State.RUNNING;
        x.owner = w.id;
        x.leaseUntil = loop.now + leaseMs;
        x.attempts++;
        int attempt = x.attempts;
        w.busy++;
        runs.started(x.job, x.at, loop.now);
        long startedAt = loop.now;
        boolean[] appliedHere = {false};
        if (heartbeat) scheduleHeartbeat(w, x, attempt);
        loop.after(x.durationMs / 2, () -> {                       // o efeito acontece no meio do job
            if (w.up) appliedHere[0] = runs.applyEffect(x.job, x.at, loop.now);
        });
        loop.after(x.durationMs, () -> finish(w, x, attempt, startedAt, appliedHere[0]));
    }

    private void scheduleHeartbeat(Worker w, Fire x, int attempt) {
        loop.after(leaseMs / 3, () -> {
            if (!w.up || x.attempts != attempt || x.state != State.RUNNING || x.owner != w.id) return;
            x.leaseUntil = loop.now + leaseMs;                     // ainda estou rodando: renova o lease
            heartbeats++;
            scheduleHeartbeat(w, x, attempt);
        });
    }

    private void finish(Worker w, Fire x, int attempt, long startedAt, boolean appliedHere) {
        if (!w.up) return;                                         // morreu antes de marcar como feito
        w.busy--;
        boolean stillMine = x.state == State.RUNNING && x.owner == w.id && x.attempts == attempt;
        if (!appliedHere || !stillMine) runs.wastedWorkMs += loop.now - startedAt;
        if (!stillMine) {
            staleCompletions++;                                    // terminou, mas outro worker já tinha pegado
            return;
        }
        x.state = State.DONE;
        maxExtraDelayMs = Math.max(maxExtraDelayMs, loop.now - x.at - x.durationMs);
    }
}
