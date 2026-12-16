package systemdesign.messaging.priorityqueue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Inversão de prioridade numa CPU com preempção, em passos de 1 ms. A tarefa baixa segura um lock; a alta
 * precisa do mesmo lock e bloqueia; as médias não precisam de lock e ocupam a CPU, então a baixa não anda,
 * não solta o lock, e a alta espera as médias. Com herança de prioridade, quem segura o lock roda com a
 * prioridade da mais urgente que está esperando por ele.
 */
public final class InversionModel {

    public static final class Task {
        final String name;
        final int prio;          // 0 = mais alta
        final long arrival;
        final boolean needsLock;
        int remaining;
        long finish = -1;

        public Task(String name, int prio, long arrival, int workMs, boolean needsLock) {
            this.name = name;
            this.prio = prio;
            this.arrival = arrival;
            this.remaining = workMs;
            this.needsLock = needsLock;
        }
    }

    /** Roda até todas terminarem; devolve o instante de término de cada tarefa, por nome. */
    public static Map<String, Long> run(List<Task> tasks, boolean inheritance) {
        Task holder = null;
        long t = 0;
        int left = tasks.size();
        while (left > 0) {
            List<Task> ready = new ArrayList<>();
            for (Task k : tasks) {
                if (k.arrival > t || k.remaining == 0) {
                    continue;
                }
                if (k.needsLock && holder != null && holder != k) {
                    continue;                    // bloqueada no lock
                }
                ready.add(k);
            }
            Task run = null;
            int best = Integer.MAX_VALUE;
            for (Task k : ready) {
                int p = effective(k, tasks, holder, inheritance, t);
                if (p < best || (p == best && k.arrival < run.arrival)) {
                    best = p;
                    run = k;
                }
            }
            if (run != null) {
                if (run.needsLock && holder == null) {
                    holder = run;
                }
                run.remaining--;
                if (run.remaining == 0) {
                    run.finish = t + 1;
                    left--;
                    if (holder == run) {
                        holder = null;
                    }
                }
            }
            t++;
        }
        Map<String, Long> out = new LinkedHashMap<>();
        for (Task k : tasks) {
            out.put(k.name, k.finish);
        }
        return out;
    }

    static int effective(Task k, List<Task> tasks, Task holder, boolean inheritance, long t) {
        int p = k.prio;
        if (inheritance && k == holder) {
            for (Task w : tasks) {
                if (w != k && w.needsLock && w.remaining > 0 && w.arrival <= t) {
                    p = Math.min(p, w.prio);    // herda a prioridade de quem espera o lock
                }
            }
        }
        return p;
    }
}
