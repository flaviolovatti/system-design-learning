package systemdesign.ratelimiting.tokenbucket;

import systemdesign.ratelimiting.common.Clock;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.RateLimiter;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Rate limiter "por chave": mantém um TokenBucket independente para cada cliente
 * (userId, API key, IP...). Assim um cliente abusivo não consome a cota dos outros.
 *
 * Limitações desta versão (in-memory, um único processo) — pontos clássicos de entrevista:
 *  - Os baldes vivem na memória desta instância. Com N instâncias atrás de um load balancer,
 *    cada uma tem seu próprio balde e o cliente ganha N vezes a cota. Solução distribuída:
 *    guardar (tokens, lastRefill) no Redis e fazer refill+consumo num script Lua atômico.
 *  - O mapa nunca é limpo. Em produção, use expiração (ex.: Caffeine com expireAfterAccess,
 *    ou TTL no Redis): um balde ocioso há tempo suficiente estaria cheio de qualquer forma,
 *    então pode ser descartado e recriado cheio sem mudar o comportamento.
 */
public final class TokenBucketRateLimiter implements RateLimiter {

    private final long capacity;
    private final double refillTokensPerSecond;
    private final Clock clock;
    private final ConcurrentMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(long capacity, double refillTokensPerSecond, Clock clock) {
        this.capacity = capacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
        this.clock = clock;
    }

    @Override
    public Decision tryAcquire(String key) {
        return tryAcquire(key, 1);
    }

    public Decision tryAcquire(String key, int permits) {
        // computeIfAbsent é atômico: duas threads do mesmo cliente nunca criam dois baldes.
        TokenBucket bucket = buckets.computeIfAbsent(
                key, k -> new TokenBucket(capacity, refillTokensPerSecond, clock));
        return bucket.tryConsume(permits);
    }

    @Override
    public long limit() {
        return capacity;
    }

    @Override
    public String name() {
        return "Token bucket";
    }

    public int trackedClients() {
        return buckets.size();
    }
}
