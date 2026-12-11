package systemdesign.resilience.bulkhead;

import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * BULKHEAD POR SEMÁFORO — limita quantas chamadas a UMA dependência podem estar em
 * andamento ao mesmo tempo.
 *
 * O nome vem dos compartimentos estanques de um navio: se o casco fura, a água enche um
 * compartimento, e não o navio inteiro. Aqui, se o Payments trava, ele pode prender no
 * máximo {@code maxConcurrent} threads; o resto do serviço continua com as suas.
 *
 * A chamada roda na PRÓPRIA thread de quem chamou. O semáforo só controla a entrada:
 *   - maxWaitMillis = 0: compartimento cheio → recusa na hora (BulkheadFullException);
 *   - maxWaitMillis > 0: espera uma vaga por até esse tempo. Troca recusa por latência,
 *     como a fila do leaky bucket (exemplo 03).
 *
 * Barato (sem threads extras) e suficiente na maioria dos casos. Limitação: não consegue
 * impor timeout. Se a dependência não tem timeout próprio, a thread fica presa mesmo assim;
 * para isso existe o {@link ThreadPoolBulkhead}.
 */
public final class SemaphoreBulkhead {

    private final String name;
    private final int maxConcurrent;
    private final long maxWaitMillis;
    private final Semaphore permits;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxObserved = new AtomicInteger();
    private final AtomicLong rejected = new AtomicLong();

    public SemaphoreBulkhead(String name, int maxConcurrent, long maxWaitMillis) {
        this.name = name;
        this.maxConcurrent = maxConcurrent;
        this.maxWaitMillis = maxWaitMillis;
        this.permits = new Semaphore(maxConcurrent, true);   // justo: quem espera há mais tempo entra primeiro
    }

    public <T> T execute(Callable<T> call) throws Exception {
        boolean acquired = maxWaitMillis == 0
                ? permits.tryAcquire()
                : permits.tryAcquire(maxWaitMillis, TimeUnit.MILLISECONDS);
        if (!acquired) {
            rejected.incrementAndGet();
            throw new BulkheadFullException(name, maxConcurrent);
        }
        maxObserved.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        try {
            return call.call();
        } finally {
            inFlight.decrementAndGet();
            permits.release();                                // sempre devolve a vaga, mesmo com exceção
        }
    }

    public int maxObservedConcurrency() {
        return maxObserved.get();
    }

    public long rejectedCalls() {
        return rejected.get();
    }
}
