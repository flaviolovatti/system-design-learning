package systemdesign.resilience.bulkhead;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Modelos em tempo virtual (passos de 1 ms) dos cenários 3 e 4 do demo.
 *
 * As classes {@link SemaphoreBulkhead} e {@link ThreadPoolBulkhead} rodam com threads de verdade, e
 * o tempo real varia alguns milissegundos a cada execução. Para a saída do demo ser sempre igual, os
 * números vêm destes modelos, que seguem as mesmas regras:
 *  - semáforo justo (FIFO), espera máxima por vaga, depois recusa;
 *  - pool fixo com fila limitada (AbortPolicy); no timeout, o chamador cancela a tarefa. Tarefa na
 *    fila cancelada continua ocupando a vaga da fila até uma thread retirá-la (como no
 *    ThreadPoolExecutor, que não remove tarefas canceladas da fila); tarefa rodando só libera a
 *    thread se responder à interrupção.
 * Em ms simultâneos, a ordem é: tarefas que terminam → timeouts → chegadas.
 */
final class BulkheadModels {

    private BulkheadModels() {}

    /** Resultado do semáforo: aceitas, recusadas e a maior espera de um chamador (fila + serviço). */
    record SemaphoreResult(int ok, int rejected, int maxConcurrency, long slowestCallerMs) {}

    /** n chamadas chegam juntas em t=0; limite de vagas, serviço fixo e espera máxima por vaga. */
    static SemaphoreResult semaphore(int n, int permits, long serviceMs, long maxWaitMs) {
        int ok = 0, rejected = 0, maxConc = 0;
        long slowest = 0;
        long[] slotFreeAt = new long[permits];                       // todas livres em t=0
        for (int i = 0; i < n; i++) {                                // FIFO: a i-ésima pega a vaga que libera primeiro
            int best = 0;
            for (int s = 1; s < permits; s++) if (slotFreeAt[s] < slotFreeAt[best]) best = s;
            long start = slotFreeAt[best];
            boolean admitted = maxWaitMs == 0 ? start == 0 : start <= maxWaitMs;
            if (admitted) {
                ok++;
                slotFreeAt[best] = start + serviceMs;
                slowest = Math.max(slowest, start + serviceMs);
            } else {
                rejected++;
                slowest = Math.max(slowest, maxWaitMs);              // esperou o máximo e foi recusada
            }
        }
        maxConc = Math.min(permits, ok);
        return new SemaphoreResult(ok, rejected, maxConc, slowest);
    }

    /** Uma linha da linha do tempo do cenário 4. */
    record PoolEvent(int call, long arrivalMs, String outcome, long outcomeAtMs, int busy, int queued) {}

    record PoolResult(int timeouts, int rejected, long slowestCallerMs, List<PoolEvent> timeline) {}

    /**
     * Pool de {@code threads} + fila de {@code queueCap}; uma chamada a cada {@code everyMs} (a primeira em
     * t=everyMs); a dependência trava {@code hangMs}; o chamador desiste em {@code timeoutMs}.
     */
    static PoolResult pool(int threads, int queueCap, int calls, long everyMs, long hangMs, long timeoutMs,
                           boolean interruptible) {
        final int RUNNING = 1, QUEUED = 2, DONE = 3, REJECTED = 4;
        int[] state = new int[calls + 1];
        boolean[] cancelled = new boolean[calls + 1];
        long[] runEnd = new long[calls + 1];
        int[] runningOn = new int[threads];                           // 0 = thread livre
        Deque<Integer> queue = new ArrayDeque<>();
        PoolEvent[] events = new PoolEvent[calls + 1];
        int timeouts = 0, rejected = 0;
        long slowest = 0;
        long end = calls * everyMs + hangMs + timeoutMs + 1;
        for (long t = 0; t <= end; t++) {
            // 1) tarefas que terminam liberam a thread, que puxa a próxima da fila (pulando as canceladas)
            for (int th = 0; th < threads; th++) {
                int c = runningOn[th];
                if (c != 0 && runEnd[c] == t) { state[c] = DONE; runningOn[th] = 0; }
            }
            pullFromQueue(t, runningOn, queue, cancelled, state, runEnd, hangMs, RUNNING, DONE);
            // 2) timeouts no chamador
            for (int c = 1; c <= calls; c++) {
                long arrival = c * everyMs;
                if (state[c] == REJECTED || events[c] != null || t != arrival + timeoutMs) continue;
                if (state[c] == DONE) continue;                       // respondeu antes do timeout (não acontece aqui)
                timeouts++;
                cancelled[c] = true;
                if (state[c] == RUNNING && interruptible) {          // a interrupção libera a thread agora
                    for (int th = 0; th < threads; th++) if (runningOn[th] == c) runningOn[th] = 0;
                    state[c] = DONE;
                    pullFromQueue(t, runningOn, queue, cancelled, state, runEnd, hangMs, RUNNING, DONE);
                }
                slowest = Math.max(slowest, timeoutMs);
                events[c] = new PoolEvent(c, arrival, "timeout", t, busy(runningOn), queue.size());
            }
            // 3) chegadas
            if (t > 0 && t % everyMs == 0 && t / everyMs <= calls) {
                int c = (int) (t / everyMs);
                int free = -1;
                for (int th = 0; th < threads; th++) if (runningOn[th] == 0) { free = th; break; }
                if (free >= 0) { runningOn[free] = c; state[c] = RUNNING; runEnd[c] = t + hangMs; }
                else if (queue.size() < queueCap) { queue.addLast(c); state[c] = QUEUED; }
                else {
                    state[c] = REJECTED;
                    rejected++;
                    events[c] = new PoolEvent(c, t, "RECUSADA", t, busy(runningOn), queue.size());
                }
            }
        }
        List<PoolEvent> timeline = new ArrayList<>();
        for (int c = 1; c <= calls; c++) timeline.add(events[c]);
        return new PoolResult(timeouts, rejected, slowest, timeline);
    }

    private static void pullFromQueue(long t, int[] runningOn, Deque<Integer> queue, boolean[] cancelled,
                                      int[] state, long[] runEnd, long hangMs, int RUNNING, int DONE) {
        for (int th = 0; th < runningOn.length; th++) {
            while (runningOn[th] == 0 && !queue.isEmpty()) {
                int next = queue.pollFirst();
                if (cancelled[next]) { state[next] = DONE; continue; } // tarefa cancelada: a thread só descarta
                runningOn[th] = next; state[next] = RUNNING; runEnd[next] = t + hangMs;
            }
        }
    }

    private static int busy(int[] runningOn) {
        int n = 0;
        for (int c : runningOn) if (c != 0) n++;
        return n;
    }
}
