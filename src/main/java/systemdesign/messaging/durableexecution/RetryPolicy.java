package systemdesign.messaging.durableexecution;

import java.util.Set;

/**
 * Política de retry de uma atividade, no formato do Temporal: intervalo inicial, coeficiente de backoff,
 * teto do intervalo, máximo de tentativas (0 = sem limite) e tipos de erro que não se repetem.
 */
public record RetryPolicy(long initialMs, double coefficient, long maxIntervalMs, int maxAttempts, Set<String> nonRetryable) {

    /** Os padrões do Temporal: 1 s, ×2, teto de 100 × o inicial, tentativas ilimitadas. */
    public static RetryPolicy defaults() {
        return new RetryPolicy(1_000, 2.0, 100_000, 0, Set.of());
    }

    public RetryPolicy maxAttempts(int n) {
        return new RetryPolicy(initialMs, coefficient, maxIntervalMs, n, nonRetryable);
    }

    public RetryPolicy nonRetryable(String... types) {
        return new RetryPolicy(initialMs, coefficient, maxIntervalMs, maxAttempts, Set.of(types));
    }

    /** Espera antes da tentativa {@code attempt + 1}, depois de a tentativa {@code attempt} falhar. */
    public long delayAfter(int attempt) {
        double d = initialMs * Math.pow(coefficient, attempt - 1);
        return (long) Math.min(d, maxIntervalMs);
    }

    boolean exhausted(int attempt) {
        return maxAttempts > 0 && attempt >= maxAttempts;
    }
}
