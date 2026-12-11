package systemdesign.messaging.deadletter;

import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * Consumidores numa simulação de eventos discretos (tempo em ms, determinística).
 *
 * Cada worker repete: receive(1) → processa por um tempo → sucesso: delete; falha: depende da
 * política. Se não houver mensagem, espera {@code POLL_MS} (o "long polling").
 */
final class WorkerPool {

    enum Outcome { OK, TRANSIENT, PERMANENT }

    /** Decide o resultado de uma tentativa (a "lógica de negócio" simulada). */
    interface Handler {
        Outcome handle(MessageQueue.Message m, int receiveCount, long now);
    }

    /** O que o worker faz quando a tentativa falha. */
    enum OnFailure {
        WAIT_VISIBILITY,      // não faz nada: a mensagem volta quando o visibility timeout vencer
        BACKOFF,              // changeVisibility com backoff exponencial + jitter
        BACKOFF_AND_SPLIT     // backoff para erro transitório; erro permanente vai direto para a DLQ
    }

    static final long POLL_MS = 100;

    private record Ev(long t, long seq, Runnable r) implements Comparable<Ev> {
        public int compareTo(Ev o) { return t != o.t ? Long.compare(t, o.t) : Long.compare(seq, o.seq); }
    }

    private final PriorityQueue<Ev> events = new PriorityQueue<>();
    private final Random rng;
    long now, seq;

    // métricas
    long attempts, succeeded, failedAttempts;
    final Map<String, Integer> successesPerBody = new HashMap<>();   // processamentos completos por mensagem
    long lastSuccessAt;

    WorkerPool(long seed) {
        this.rng = new Random(seed);
    }

    Random rng() { return rng; }

    void at(long delay, Runnable r) {
        events.add(new Ev(now + delay, seq++, r));
    }

    void runUntil(long t) {
        while (!events.isEmpty() && events.peek().t <= t) {
            Ev e = events.poll();
            now = e.t;
            e.r.run();
        }
        now = Math.max(now, t);
    }

    /**
     * Inicia {@code workers} consumidores.
     *
     * @param processMs   tempo de processamento de uma tentativa (sorteado em volta deste valor)
     * @param visibilityMs visibility timeout usado no receive
     * @param dlq         usada por BACKOFF_AND_SPLIT para erros permanentes (pode ser null)
     */
    void start(int workers, MessageQueue q, MessageQueue dlq, Handler handler, long processMs, long visibilityMs,
               OnFailure onFailure, long baseBackoffMs) {
        for (int w = 0; w < workers; w++) at(rng.nextInt(50), () -> loop(q, dlq, handler, processMs, visibilityMs, onFailure, baseBackoffMs));
    }

    private void loop(MessageQueue q, MessageQueue dlq, Handler handler, long processMs, long visibilityMs,
                      OnFailure onFailure, long baseBackoffMs) {
        var got = q.receive(1, visibilityMs);
        if (got.isEmpty()) {
            at(POLL_MS, () -> loop(q, dlq, handler, processMs, visibilityMs, onFailure, baseBackoffMs));
            return;
        }
        MessageQueue.Received r = got.getFirst();
        attempts++;
        long work = Math.max(1, Math.round(processMs * (0.5 + rng.nextDouble())));
        at(work, () -> {
            Outcome o = handler.handle(r.message(), r.receiveCount(), now);
            if (o == Outcome.OK) {
                succeeded++;
                lastSuccessAt = now;
                successesPerBody.merge(r.message().body(), 1, Integer::sum);
                q.delete(r.receiptHandle());               // pode falhar se o prazo já venceu (handle velho)
            } else {
                failedAttempts++;
                if (onFailure == OnFailure.BACKOFF_AND_SPLIT && o == Outcome.PERMANENT && dlq != null) {
                    dlq.send(r.message().body(), r.message().group());   // não adianta repetir
                    q.delete(r.receiptHandle());
                } else if (onFailure != OnFailure.WAIT_VISIBILITY) {
                    long cap = baseBackoffMs << Math.min(r.receiveCount() - 1, 10);
                    q.changeVisibility(r.receiptHandle(), rng.nextLong(cap / 2, cap + 1));   // exponencial + jitter
                }
            }
            loop(q, dlq, handler, processMs, visibilityMs, onFailure, baseBackoffMs);
        });
    }

    long duplicates() {
        return successesPerBody.values().stream().filter(n -> n > 1).mapToLong(n -> n - 1).sum();
    }
}
