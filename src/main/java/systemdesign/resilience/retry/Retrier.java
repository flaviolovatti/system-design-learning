package systemdesign.resilience.retry;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Executa uma chamada com retry. A cada falha, decide nesta ordem:
 *
 *   1. o erro é RETENTÁVEL?        400, "cartão recusado": não adianta repetir → falha já
 *   2. ainda há TENTATIVAS?        maxAttempts inclui a primeira
 *   3. quanto ESPERAR?             backoff; se o servidor mandou Retry-After, pelo menos isso
 *   4. cabe no DEADLINE?           se a espera passa do prazo total, desiste agora, sem dormir à toa
 *   5. há ORÇAMENTO?               sem token no RetryBudget, não repete (evita tempestade)
 *   6. dorme e tenta de novo
 *
 * Regra que não está no código, mas é a mais importante: só faça retry de operações
 * IDEMPOTENTES (repetir não muda o resultado). Para as outras, como cobrar um cartão,
 * use uma chave de idempotência (Cenário 4 do demo).
 *
 * O tempo vem de {@link Time}, para os testes poderem avançar o relógio sem dormir de verdade.
 */
public final class Retrier {

    /** Fonte de tempo e de espera. A real dorme; a falsa só avança o relógio. */
    public interface Time {
        long nowMillis();

        void sleep(Duration d) throws InterruptedException;

        static Time system() {
            return new Time() {
                public long nowMillis() {
                    return System.currentTimeMillis();
                }

                public void sleep(Duration d) throws InterruptedException {
                    Thread.sleep(d);
                }
            };
        }
    }

    /**
     * @param maxAttempts total de tentativas, incluindo a primeira
     * @param deadline    prazo total da operação (null = sem prazo)
     * @param budget      orçamento compartilhado de retries (null = sem orçamento)
     */
    public record Config(int maxAttempts, Backoff backoff, Predicate<Throwable> retryOn,
                         Duration deadline, RetryBudget budget) {}

    private final String name;
    private final Config cfg;
    private final Time time;
    private final Consumer<String> events;

    public Retrier(String name, Config cfg, Time time, Consumer<String> events) {
        this.name = name;
        this.cfg = cfg;
        this.time = time;
        this.events = events;
    }

    public <T> T execute(Callable<T> call) throws Exception {
        if (cfg.budget() != null) cfg.budget().deposit();     // toda requisição original alimenta o orçamento
        long start = time.nowMillis();
        Duration previous = Duration.ZERO;
        Exception first = null;

        for (int attempt = 1; ; attempt++) {
            try {
                return call.call();
            } catch (Exception e) {
                if (first == null) first = e; else first.addSuppressed(e);

                if (!cfg.retryOn().test(e)) {                                   // 1
                    log(start, "tentativa %d: %s → não retentável, desiste", attempt, e.getMessage());
                    throw first;
                }
                if (attempt >= cfg.maxAttempts()) {                             // 2
                    log(start, "tentativa %d: %s → acabaram as %d tentativas", attempt, e.getMessage(), cfg.maxAttempts());
                    throw first;
                }
                Duration delay = cfg.backoff().next(attempt, previous);        // 3
                if (e instanceof RetryAfterException ra && ra.retryAfter().compareTo(delay) > 0) {
                    delay = ra.retryAfter();
                }
                if (cfg.deadline() != null) {                                   // 4
                    long elapsed = time.nowMillis() - start;
                    if (elapsed + delay.toMillis() > cfg.deadline().toMillis()) {
                        log(start, "tentativa %d: %s → esperar %d ms estouraria o deadline de %d ms, desiste",
                                attempt, e.getMessage(), delay.toMillis(), cfg.deadline().toMillis());
                        throw first;
                    }
                }
                if (cfg.budget() != null && !cfg.budget().tryWithdraw()) {      // 5
                    log(start, "tentativa %d: %s → sem orçamento de retry, desiste", attempt, e.getMessage());
                    throw first;
                }
                log(start, "tentativa %d: %s → espera %d ms", attempt, e.getMessage(), delay.toMillis());
                time.sleep(delay);                                              // 6
                previous = delay;
            }
        }
    }

    private void log(long start, String fmt, Object... args) {
        events.accept(String.format("[%s] t=%,6d ms  ", name, time.nowMillis() - start) + String.format(fmt, args));
    }
}
