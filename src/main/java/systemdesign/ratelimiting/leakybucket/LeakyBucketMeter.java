package systemdesign.ratelimiting.leakybucket;

import systemdesign.ratelimiting.common.Clock;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.RateLimiter;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * LEAKY BUCKET COMO MEDIDOR (meter / policing).
 *
 * Imagine um balde com um furo no fundo:
 *  - cada requisição DESPEJA 1 unidade de água no balde;
 *  - o furo VAZA a uma taxa constante (unidades por segundo);
 *  - se a requisição faria o balde transbordar (nível + 1 > capacidade), ela é rejeitada.
 *
 * O nível é atualizado de forma preguiçosa, igual ao refill do token bucket:
 *
 *      nível = max(0, nível − tempoDecorrido × taxa)
 *
 * Equivalência importante: isso é o token bucket "de cabeça para baixo".
 * Faça tokens = capacidade − nível e as decisões são idênticas (o Cenário 2 do demo prova isso).
 * As requisições liberadas seguem IMEDIATAMENTE, então rajadas de até "capacidade"
 * chegam ao backend de uma vez. Para suavizar a saída, use o {@link LeakyBucketQueue}.
 */
public final class LeakyBucketMeter implements RateLimiter {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private static final class Bucket {
        double level;          // quanta "água" (requisições recentes) há no balde
        long lastLeakNanos;
    }

    private final long capacity;
    private final double leakPerSecond;
    private final Clock clock;
    private final ConcurrentMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public LeakyBucketMeter(long capacity, double leakPerSecond, Clock clock) {
        if (capacity <= 0 || leakPerSecond <= 0) throw new IllegalArgumentException("capacidade e taxa devem ser > 0");
        this.capacity = capacity;
        this.leakPerSecond = leakPerSecond;
        this.clock = clock;
    }

    @Override
    public Decision tryAcquire(String key) {
        Bucket b = buckets.computeIfAbsent(key, k -> {
            Bucket fresh = new Bucket();          // começa VAZIO (o equivalente a um token bucket cheio)
            fresh.lastLeakNanos = clock.nanoTime();
            return fresh;
        });

        synchronized (b) {
            long now = clock.nanoTime();
            leak(b, now);                                         // passo 1: vaza o que escorreu

            if (b.level + 1 <= capacity) {                        // passo 2: cabe mais 1 gota?
                b.level += 1;                                     // passo 3a: despeja e libera
                return Decision.allow((long) Math.floor(capacity - b.level));
            }

            // passo 3b: transbordaria. Espera até vazar o suficiente para caber 1.
            double excess = b.level + 1 - capacity;
            long waitNanos = (long) Math.ceil(excess / leakPerSecond * NANOS_PER_SECOND);
            return Decision.deny(0, Duration.ofNanos(waitNanos));
        }
    }

    private void leak(Bucket b, long now) {
        long elapsed = now - b.lastLeakNanos;
        if (elapsed <= 0) return;
        b.level = Math.max(0, b.level - elapsed / NANOS_PER_SECOND * leakPerSecond);
        b.lastLeakNanos = now;
    }

    @Override
    public long limit() {
        return capacity;
    }

    @Override
    public String name() {
        return "Leaky meter";
    }
}
