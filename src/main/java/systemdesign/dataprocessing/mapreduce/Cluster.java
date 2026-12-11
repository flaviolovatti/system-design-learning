package systemdesign.dataprocessing.mapreduce;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Cluster simulado: W máquinas com S slots cada e um agendador que distribui tarefas.
 *
 * O tempo é calculado, não medido, com estas premissas declaradas:
 *   disco local 100 MB/s · rede entre máquinas 50 MB/s por tarefa · início de tarefa 100 ms
 *   map: 2 µs por linha · reduce: 3 µs por registro recebido (inclui ordenar e juntar)
 * Uma máquina "lenta" multiplica a duração das suas tarefas (disco ruim, vizinho barulhento).
 *
 * Uma fase termina quando a ÚLTIMA tarefa termina: o tempo do job é a soma das fases, e o
 * reduce só começa depois de todos os maps (barreira do shuffle).
 */
final class Cluster {

    static final double DISK_MB_S = 100, NET_MB_S = 50, STARTUP_MS = 100, MAP_US = 2, REDUCE_US = 3;

    /** Uma tarefa: o que ela lê, quantos registros processa e onde os dados dela estão (vazio = vem pela rede). */
    record Task(int id, long inBytes, long records, int[] localOn, double usPerRecord) {
    }

    record Options(boolean preferLocal, int failWorker, double failAtMs, boolean outputsDieWithWorker, boolean speculate) {
        static Options plain() {
            return new Options(true, -1, 0, false, false);
        }
    }

    record Result(double makespanMs, int localTasks, int remoteTasks, int reruns, int backups, int backupWins,
                  long networkBytes, double[] finishMs, double wastedMs) {
    }

    private record Slot(int worker, double freeAt) {
    }

    private record Pending(Task task, double readyAt) {
    }

    final int workers, slots;
    final double[] slowdown;

    Cluster(int workers, int slotsPerWorker) {
        this.workers = workers;
        this.slots = slotsPerWorker;
        this.slowdown = new double[workers];
        Arrays.fill(slowdown, 1);
    }

    double duration(Task t, int worker, boolean local) {
        double ioMs = t.inBytes() / ((local ? DISK_MB_S : NET_MB_S) * 1e6) * 1000;
        double cpuMs = t.records() * t.usPerRecord() / 1000;
        return (STARTUP_MS + ioMs + cpuMs) * slowdown[worker];
    }

    private static boolean isLocal(Task t, int worker) {
        if (t.localOn() == null) return false;
        for (int w : t.localOn()) if (w == worker) return true;
        return false;
    }

    Result run(List<Task> tasks, Options o) {
        PriorityQueue<Slot> pq = new PriorityQueue<>((a, b) -> a.freeAt != b.freeAt ? Double.compare(a.freeAt, b.freeAt) : Integer.compare(a.worker, b.worker));
        for (int w = 0; w < workers; w++) for (int s = 0; s < slots; s++) pq.add(new Slot(w, 0));
        List<Pending> pending = new ArrayList<>();
        for (Task t : tasks) pending.add(new Pending(t, 0));
        int n = tasks.size();
        double[] finish = new double[n], start = new double[n];
        Arrays.fill(finish, Double.POSITIVE_INFINITY);
        int[] onWorker = new int[n];
        boolean[] backedUp = new boolean[n];
        boolean failed = false;
        int local = 0, remote = 0, reruns = 0, backups = 0, backupWins = 0;
        long net = 0;
        double wasted = 0;
        boolean failurePending = o.failWorker() >= 0;

        while (!pq.isEmpty()) {
            Slot slot = pq.poll();
            double t = slot.freeAt();
            if (failurePending && !failed && t >= o.failAtMs()) {
                failed = true;
                if (o.outputsDieWithWorker()) {                        // saída do map fica no disco local: some junto
                    for (int i = 0; i < n; i++) {
                        if (onWorker[i] == o.failWorker() && finish[i] <= o.failAtMs()) {
                            pending.add(new Pending(tasks.get(i), o.failAtMs()));
                            wasted += finish[i] - start[i];
                            finish[i] = Double.POSITIVE_INFINITY;
                            reruns++;
                        }
                    }
                }
            }
            if (failed && slot.worker() == o.failWorker()) continue;  // máquina morta: o slot some

            Pending pick = null;
            for (Pending p : pending) {
                if (p.readyAt() > t) continue;
                if (pick == null) pick = p;
                if (o.preferLocal() && isLocal(p.task(), slot.worker())) { pick = p; break; }
            }
            if (pick == null) {
                double next = Double.POSITIVE_INFINITY;
                for (Pending p : pending) next = Math.min(next, p.readyAt());
                if (failurePending && !failed) next = Math.min(next, o.failAtMs());
                if (next < Double.POSITIVE_INFINITY) {
                    pq.add(new Slot(slot.worker(), Math.max(next, t)));
                    continue;
                }
                if (o.speculate()) {                                   // nada na fila: cópia de quem vai demorar mais
                    int worst = -1;
                    for (int i = 0; i < n; i++) {
                        if (backedUp[i] || finish[i] <= t || finish[i] == Double.POSITIVE_INFINITY) continue;
                        if (worst < 0 || finish[i] > finish[worst]) worst = i;
                    }
                    if (worst >= 0) {
                        Task task = tasks.get(worst);
                        double end = t + duration(task, slot.worker(), isLocal(task, slot.worker()));
                        backedUp[worst] = true;
                        backups++;
                        if (end < finish[worst]) {
                            wasted += finish[worst] - t;               // a original é cancelada quando a cópia termina
                            finish[worst] = end;
                            backupWins++;
                        } else {
                            wasted += end - t;
                        }
                        pq.add(new Slot(slot.worker(), Math.min(end, finish[worst])));
                    }
                }
                continue;
            }
            pending.remove(pick);
            Task task = pick.task();
            boolean isLoc = isLocal(task, slot.worker());
            if (isLoc) local++; else { remote++; net += task.inBytes(); }
            double end = t + duration(task, slot.worker(), isLoc);
            if (failurePending && !failed && slot.worker() == o.failWorker() && end > o.failAtMs()) {
                pending.add(new Pending(task, o.failAtMs()));         // morre no meio: volta para a fila
                wasted += o.failAtMs() - t;
                reruns++;
                pq.add(new Slot(slot.worker(), o.failAtMs()));
                continue;
            }
            start[task.id()] = t;
            finish[task.id()] = end;
            onWorker[task.id()] = slot.worker();
            pq.add(new Slot(slot.worker(), end));
        }
        double makespan = 0;
        for (double f : finish) makespan = Math.max(makespan, f);
        return new Result(makespan, local, remote, reruns, backups, backupWins, net, finish, wasted);
    }

    // ---------- construir as tarefas a partir dos dados reais ----------

    static List<Task> mapTasks(List<LogData.Split> splits) {
        List<Task> out = new ArrayList<>();
        for (LogData.Split s : splits) out.add(new Task(s.id(), s.bytes(), s.lines().size(), s.replicas(), MAP_US));
        return out;
    }

    static List<Task> reduceTasks(long[] records, long[] bytes) {
        List<Task> out = new ArrayList<>();
        for (int r = 0; r < records.length; r++) out.add(new Task(r, bytes[r], records[r], null, REDUCE_US));
        return out;
    }
}
