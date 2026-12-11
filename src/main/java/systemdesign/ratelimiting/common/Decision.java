package systemdesign.ratelimiting.common;

import java.time.Duration;

/**
 * Resultado de uma tentativa de consumir tokens.
 *
 * @param allowed         se a requisição pode seguir
 * @param remaining quantas requisições ainda cabem agora (vai no header X-RateLimit-Remaining)
 * @param retryAfter      quanto tempo esperar até haver tokens suficientes (Duration.ZERO se allowed)
 */
public record Decision(boolean allowed, long remaining, Duration retryAfter) {

    public static Decision allow(long remaining) {
        return new Decision(true, remaining, Duration.ZERO);
    }

    public static Decision deny(long remaining, Duration retryAfter) {
        return new Decision(false, remaining, retryAfter);
    }
}
