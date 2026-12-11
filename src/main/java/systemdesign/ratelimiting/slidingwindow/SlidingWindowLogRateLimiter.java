package systemdesign.ratelimiting.slidingwindow;

import systemdesign.ratelimiting.common.Clock;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.RateLimiter;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * SLIDING WINDOW LOG — exato, mas caro em memória.
 *
 * Guarda o timestamp de cada requisição LIBERADA dos últimos W segundos, numa fila
 * ordenada (o mais antigo na frente). A cada nova requisição:
 *
 *   passo 1 (evict):  remove da frente tudo que é mais velho que (agora − W)
 *   passo 2 (count):  o tamanho da fila é exatamente quantas requisições houve na janela
 *   passo 3a:         se tamanho < limite → registra "agora" no fim e libera
 *   passo 3b:         senão nega; dá para liberar quando o mais antigo sair da janela
 *
 * A janela "desliza" junto com o relógio: ela é sempre (agora − W, agora], nunca
 * alinhada a fronteiras fixas. Por isso não existe o problema da borda do fixed window.
 *
 * Custo: até {@code limit} timestamps POR CLIENTE. Com limite 1000/min e 1 milhão de
 * clientes, são até 1 bilhão de timestamps em memória.
 *
 * Decisão de design: requisições NEGADAS não entram no log. Algumas implementações
 * registram também as negadas, o que pune quem insiste (o cliente fica bloqueado
 * enquanto continuar martelando), mas isso pode bloqueá-lo para sempre.
 */
public final class SlidingWindowLogRateLimiter implements RateLimiter {

    private final int limit;
    private final long windowNanos;
    private final Clock clock;
    private final ConcurrentMap<String, Deque<Long>> logs = new ConcurrentHashMap<>();

    public SlidingWindowLogRateLimiter(int limit, Duration window, Clock clock) {
        this.limit = limit;
        this.windowNanos = window.toNanos();
        this.clock = clock;
    }

    @Override
    public Decision tryAcquire(String key) {
        Deque<Long> log = logs.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (log) {                                   // evict + count + add atômicos
            long now = clock.nanoTime();
            long windowStart = now - windowNanos;

            while (!log.isEmpty() && log.peekFirst() <= windowStart) {   // passo 1
                log.pollFirst();
            }

            if (log.size() < limit) {                          // passo 2
                log.addLast(now);                              // passo 3a
                return Decision.allow(limit - log.size());
            }

            // passo 3b: o próximo "slot" abre quando o timestamp mais antigo sair da janela
            long oldest = log.peekFirst();
            return Decision.deny(0, Duration.ofNanos(oldest + windowNanos - now));
        }
    }

    /** Quantos timestamps estão guardados para o cliente: mostra o custo de memória. */
    public int storedTimestamps(String key) {
        Deque<Long> log = logs.get(key);
        if (log == null) return 0;
        synchronized (log) {
            return log.size();
        }
    }

    @Override
    public long limit() {
        return limit;
    }

    @Override
    public String name() {
        return "Sliding log";
    }
}
