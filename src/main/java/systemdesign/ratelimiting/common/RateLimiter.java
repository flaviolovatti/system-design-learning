package systemdesign.ratelimiting.common;

/**
 * Contrato comum a todos os algoritmos de rate limiting dos exemplos
 * (token bucket, fixed window, sliding window log, sliding window counter).
 */
public interface RateLimiter {

    /** Tenta liberar uma requisição do cliente identificado por {@code key}. */
    Decision tryAcquire(String key);

    /** Limite anunciado ao cliente (vai no header X-RateLimit-Limit). */
    long limit();

    /** Nome curto do algoritmo, usado nas saídas das demos. */
    String name();
}
