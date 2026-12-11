package systemdesign.resilience.circuitbreaker;

import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * CIRCUIT BREAKER — protege quem chama de uma dependência que está falhando.
 *
 * Três estados, como um disjuntor elétrico:
 *
 *   CLOSED ──(taxa de falha ≥ limite na janela)──► OPEN ──(passou openMillis)──► HALF_OPEN
 *     ▲                                             ▲                                │
 *     └──────────(N chamadas de teste OK)───────────┼────────────(1 falha)───────────┘
 *
 *  - CLOSED: chamadas passam normalmente. Os resultados vão para uma janela deslizante
 *    das últimas {@code windowSize} chamadas. Chamada LENTA (≥ slowCallMillis) conta como
 *    falha: uma dependência que responde em 30 s é tão ruim quanto uma que não responde.
 *  - OPEN: nenhuma chamada passa; o chamador recebe "não permitido" na hora e usa um
 *    fallback. Isso libera as threads do chamador e dá folga para a dependência se recuperar.
 *  - HALF_OPEN: deixa passar só {@code halfOpenPermits} chamadas de teste. Todas OK → CLOSED.
 *    Uma falha → OPEN de novo.
 *
 * As transições acontecem de forma preguiçosa, na próxima chamada (como o refill do token
 * bucket): não há timer nem thread para "abrir" ou "fechar" o disjuntor.
 *
 * GERAÇÃO: cada transição incrementa {@code generation}. Uma chamada liberada em CLOSED que
 * termina depois que o disjuntor já abriu traz um resultado ATRASADO, de outro estado; ele é
 * ignorado. Sem isso, um sucesso antigo poderia fechar um disjuntor que acabou de abrir.
 *
 * Simplificação didática: um único lock (synchronized). Bibliotecas como Resilience4j usam
 * estruturas lock-free, mas a máquina de estados é a mesma.
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    /**
     * @param windowSize           quantas chamadas recentes a janela deslizante guarda
     * @param minimumCalls         mínimo de chamadas na janela antes de avaliar a taxa
     * @param failureRateThreshold fração (0..1) de falhas que abre o disjuntor
     * @param slowCallMillis       chamadas com essa duração ou mais contam como falha
     * @param openMillis           quanto tempo fica OPEN antes de tentar HALF_OPEN
     * @param halfOpenPermits      quantas chamadas de teste em HALF_OPEN
     */
    public record Config(int windowSize, int minimumCalls, double failureRateThreshold,
                         long slowCallMillis, long openMillis, int halfOpenPermits) {}

    /** Autorização para UMA chamada. Informe o resultado exatamente uma vez. */
    public final class Permit {
        private final long generation;
        private boolean reported;

        private Permit(long generation) {
            this.generation = generation;
        }

        public void onSuccess(long durationMillis) {
            report(this, true, durationMillis);
        }

        public void onFailure(long durationMillis) {
            report(this, false, durationMillis);
        }
    }

    private final String name;
    private final Config cfg;
    private final LongSupplier nowMillis;
    private final Consumer<String> events;

    // --- estado, protegido por "this"
    private State state = State.CLOSED;
    private long generation;
    private final boolean[] window;          // anel: true = falha
    private int windowNext, windowCount, windowFailures;
    private long openedAt;
    private int halfOpenInFlight, halfOpenSuccesses;
    private long notPermitted;

    public CircuitBreaker(String name, Config cfg, LongSupplier nowMillis, Consumer<String> events) {
        this.name = name;
        this.cfg = cfg;
        this.nowMillis = nowMillis;
        this.events = events;
        this.window = new boolean[cfg.windowSize()];
    }

    // ------------------------------------------------------------------ API de alto nível

    /** Executa a ação protegida; se o disjuntor não deixar ou a ação falhar, usa o fallback. */
    public <T> T execute(Callable<T> action, Function<Throwable, T> fallback) {
        Permit permit = tryAcquire();
        if (permit == null) return fallback.apply(new CallNotPermittedException(name));
        long start = nowMillis.getAsLong();
        try {
            T result = action.call();
            permit.onSuccess(nowMillis.getAsLong() - start);
            return result;
        } catch (Exception e) {
            permit.onFailure(nowMillis.getAsLong() - start);
            return fallback.apply(e);
        }
    }

    // ------------------------------------------------------------------ API de baixo nível

    /** Retorna uma autorização, ou null se o disjuntor não deixa passar agora. */
    public synchronized Permit tryAcquire() {
        long now = nowMillis.getAsLong();
        if (state == State.OPEN) {
            if (now - openedAt < cfg.openMillis()) {      // ainda esfriando: falha rápida
                notPermitted++;
                return null;
            }
            transition(State.HALF_OPEN, now, "passaram " + cfg.openMillis() + " ms em OPEN");
        }
        if (state == State.HALF_OPEN) {
            if (halfOpenInFlight + halfOpenSuccesses >= cfg.halfOpenPermits()) {   // vagas de teste esgotadas
                notPermitted++;
                return null;
            }
            halfOpenInFlight++;
        }
        return new Permit(generation);
    }

    private synchronized void report(Permit p, boolean success, long durationMillis) {
        if (p.reported) throw new IllegalStateException("resultado já informado");
        p.reported = true;
        if (p.generation != generation) return;            // resultado atrasado de outro estado: ignora

        boolean failure = !success || durationMillis >= cfg.slowCallMillis();
        long now = nowMillis.getAsLong();

        switch (state) {
            case CLOSED -> {
                record(failure);
                if (windowCount >= cfg.minimumCalls() && failureRate() >= cfg.failureRateThreshold()) {
                    transition(State.OPEN, now, String.format("%.0f%% de falha nas últimas %d chamadas",
                            failureRate() * 100, windowCount));
                }
            }
            case HALF_OPEN -> {
                halfOpenInFlight--;
                if (failure) {
                    transition(State.OPEN, now, "chamada de teste falhou");
                } else if (++halfOpenSuccesses >= cfg.halfOpenPermits()) {
                    transition(State.CLOSED, now, cfg.halfOpenPermits() + " chamadas de teste OK");
                }
            }
            case OPEN -> { /* nenhuma chamada desta geração deveria existir */ }
        }
    }

    // ------------------------------------------------------------------ internos

    private void record(boolean failure) {
        if (windowCount == window.length) {               // janela cheia: sai a mais antiga
            if (window[windowNext]) windowFailures--;
        } else {
            windowCount++;
        }
        window[windowNext] = failure;
        if (failure) windowFailures++;
        windowNext = (windowNext + 1) % window.length;
    }

    private double failureRate() {
        return windowCount == 0 ? 0 : (double) windowFailures / windowCount;
    }

    private void transition(State to, long now, String reason) {
        events.accept(String.format("t=%,7d ms  [%s] %s → %s (%s)", now, name, state, to, reason));
        state = to;
        generation++;
        switch (to) {
            case CLOSED -> {
                windowNext = windowCount = windowFailures = 0;
                java.util.Arrays.fill(window, false);
            }
            case OPEN -> openedAt = now;
            case HALF_OPEN -> halfOpenInFlight = halfOpenSuccesses = 0;
        }
    }

    // ------------------------------------------------------------------ observabilidade

    public synchronized State state() {
        return state;
    }

    public synchronized long notPermittedCalls() {
        return notPermitted;
    }

    public synchronized String windowSummary() {
        return String.format("%d/%d falhas", windowFailures, windowCount);
    }
}
