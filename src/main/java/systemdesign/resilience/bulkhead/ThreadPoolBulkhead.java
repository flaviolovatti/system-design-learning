package systemdesign.resilience.bulkhead;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * BULKHEAD POR POOL DE THREADS — a dependência ganha um pool PRÓPRIO, com fila limitada.
 *
 *   thread do chamador ──submit──► [ fila (até Q) ] ──► [ pool de N threads ] ──► dependência
 *        │                              │
 *        └── espera no máximo "timeout"  └── pool e fila cheios → BulkheadFullException
 *
 * Vantagem sobre o semáforo: a thread do chamador nunca fica presa além do timeout, mesmo
 * que a biblioteca da dependência não tenha timeout nenhum. Foi o modelo padrão do Hystrix.
 *
 * O detalhe que pega muita gente: quando o chamador desiste (timeout), a tarefa CONTINUA
 * rodando numa thread do pool. Ela só para se responder a interrupção e alguém chamar
 * cancel(true). Uma tarefa que ignora interrupção segura a thread até terminar, e o pool
 * enche do mesmo jeito (Cenário 4 do demo). O compartimento continua cheio, só que agora
 * a água está contida nele.
 *
 * Custos: threads extras por dependência, troca de contexto, e ThreadLocals (contexto de
 * segurança, MDC de log, transação) não atravessam para a thread do pool automaticamente.
 */
public final class ThreadPoolBulkhead implements AutoCloseable {

    private final String name;
    private final int threads;
    private final ThreadPoolExecutor pool;
    private final AtomicLong rejected = new AtomicLong();

    public ThreadPoolBulkhead(String name, int threads, int queueCapacity) {
        this.name = name;
        this.threads = threads;
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),             // fila LIMITADA: nunca use uma ilimitada aqui
                r -> new Thread(r, name + "-" + seq.incrementAndGet()),
                new ThreadPoolExecutor.AbortPolicy());               // cheio → RejectedExecutionException
    }

    /**
     * Executa no pool do compartimento e espera no máximo {@code timeout}.
     *
     * @param interruptOnTimeout se true, tenta interromper a tarefa quando o chamador desiste
     */
    public <T> T call(Callable<T> task, Duration timeout, boolean interruptOnTimeout)
            throws TimeoutException, ExecutionException, InterruptedException {
        Future<T> future;
        try {
            future = pool.submit(task);
        } catch (RejectedExecutionException e) {
            rejected.incrementAndGet();
            throw new BulkheadFullException(name, threads);
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(interruptOnTimeout);   // sem interrupção, a tarefa segue ocupando a thread
            throw e;
        }
    }

    public int activeThreads() {
        return pool.getActiveCount();
    }

    public int queued() {
        return pool.getQueue().size();
    }

    public long rejectedCalls() {
        return rejected.get();
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
