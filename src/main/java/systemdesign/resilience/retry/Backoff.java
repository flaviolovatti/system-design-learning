package systemdesign.resilience.retry;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Quanto esperar antes da próxima tentativa.
 *
 * As estratégias seguem o artigo "Exponential Backoff And Jitter" (Marc Brooker, AWS, 2015):
 *
 *   fixo               espera = d                                 → todos voltam juntos
 *   exponencial        espera = min(cap, base × 2^(n−1))           → espaça, mas todos voltam juntos
 *   full jitter        espera = aleatório(0, exponencial)          → espalha bem; o recomendado
 *   equal jitter       espera = exp/2 + aleatório(0, exp/2)        → nunca espera "quase zero"
 *   decorrelated       espera = min(cap, aleatório(base, anterior × 3))
 *
 * O ponto central: sem aleatoriedade, clientes que falharam juntos tentam de novo JUNTOS,
 * e cada nova onda derruba o servidor de novo (Cenário 2 do demo).
 */
@FunctionalInterface
public interface Backoff {

    /**
     * @param retry    número do retry (1 = primeira repetição)
     * @param previous espera usada antes (Duration.ZERO no primeiro retry)
     */
    Duration next(int retry, Duration previous);

    static Backoff none() {
        return (n, prev) -> Duration.ofMillis(1);
    }

    static Backoff fixed(Duration d) {
        return (n, prev) -> d;
    }

    static Backoff exponential(Duration base, Duration cap) {
        return (n, prev) -> Duration.ofMillis(exp(base, cap, n));
    }

    static Backoff fullJitter(Duration base, Duration cap, RandomGenerator rng) {
        return (n, prev) -> Duration.ofMillis(rng.nextLong(exp(base, cap, n) + 1));
    }

    static Backoff equalJitter(Duration base, Duration cap, RandomGenerator rng) {
        return (n, prev) -> {
            long half = exp(base, cap, n) / 2;
            return Duration.ofMillis(half + rng.nextLong(half + 1));
        };
    }

    static Backoff decorrelatedJitter(Duration base, Duration cap, RandomGenerator rng) {
        return (n, prev) -> {
            long b = base.toMillis();
            long upper = Math.max(b, (prev.isZero() ? b : prev.toMillis()) * 3);
            return Duration.ofMillis(Math.min(cap.toMillis(), b + rng.nextLong(upper - b + 1)));
        };
    }

    /** min(cap, base × 2^(n−1)), sem overflow. */
    private static long exp(Duration base, Duration cap, int n) {
        long shift = Math.min(n - 1, 30);
        return Math.min(cap.toMillis(), base.toMillis() << shift);
    }
}
