package systemdesign.resilience.retry;

import java.time.Duration;

/**
 * Falha temporária em que o servidor disse quando voltar (HTTP 429 ou 503 com o header
 * Retry-After, como o rate limiter do exemplo 01 devolve). O retrier espera PELO MENOS isso.
 */
public final class RetryAfterException extends RuntimeException {

    private final Duration retryAfter;

    public RetryAfterException(String message, Duration retryAfter) {
        super(message, null, false, false);
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}
