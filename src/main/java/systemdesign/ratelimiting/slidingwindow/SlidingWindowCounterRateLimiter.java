package systemdesign.ratelimiting.slidingwindow;

import systemdesign.ratelimiting.common.Clock;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.RateLimiter;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * SLIDING WINDOW COUNTER — aproximação barata do sliding log.
 *
 * Mantém só DOIS contadores de janelas fixas: a janela atual e a anterior.
 * Para estimar quantas requisições houve nos últimos W segundos, assume que as
 * requisições da janela anterior foram distribuídas UNIFORMEMENTE dentro dela,
 * e conta só a fração dela que ainda está "dentro" da janela deslizante:
 *
 *        janela anterior          janela atual
 *   |-----------------------|-----------------------|
 *              |<========= W (deslizante) ==========>|  agora
 *              |<-- 70% -->|<------- 30% ---------->|
 *
 *   estimativa = anterior × (1 − fraçãoDecorridaDaAtual) + atual
 *              = anterior × 0,7 + atual
 *
 * Memória: 3 números por cliente, independentemente do limite.
 * Precisão: erra quando o tráfego da janela anterior NÃO foi uniforme (ex.: tudo no
 * final dela). Na prática o erro é pequeno; a Cloudflare reportou 0,003% de requisições
 * classificadas errado em 400 milhões analisadas.
 */
public final class SlidingWindowCounterRateLimiter implements RateLimiter {

    private static final class Counters {
        long index;      // índice da janela fixa atual
        long current;    // requisições liberadas na janela atual
        long previous;   // requisições liberadas na janela anterior
    }

    private final int limit;
    private final long windowNanos;
    private final Clock clock;
    private final ConcurrentMap<String, Counters> counters = new ConcurrentHashMap<>();

    public SlidingWindowCounterRateLimiter(int limit, Duration window, Clock clock) {
        this.limit = limit;
        this.windowNanos = window.toNanos();
        this.clock = clock;
    }

    @Override
    public Decision tryAcquire(String key) {
        Counters c = counters.computeIfAbsent(key, k -> {
            Counters fresh = new Counters();
            fresh.index = Math.floorDiv(clock.nanoTime(), windowNanos);
            return fresh;
        });

        synchronized (c) {
            long now = clock.nanoTime();
            long index = Math.floorDiv(now, windowNanos);
            roll(c, index);                                            // passo 1

            long windowStart = index * windowNanos;
            double elapsedFraction = (double) (now - windowStart) / windowNanos;
            double estimate = c.previous * (1.0 - elapsedFraction) + c.current;   // passo 2

            if (estimate + 1 <= limit) {                               // passo 3a
                c.current++;
                return Decision.allow((long) Math.floor(limit - estimate - 1));
            }
            return Decision.deny(0, retryAfter(c, now, windowStart)); // passo 3b
        }
    }

    /** Visão dos contadores e da estimativa num instante (usada na demo para explicar a conta). */
    public record Snapshot(long previous, long current, double elapsedFraction, double estimate) {}

    public Snapshot snapshot(String key) {
        Counters c = counters.get(key);
        if (c == null) return new Snapshot(0, 0, 0, 0);
        synchronized (c) {
            long now = clock.nanoTime();
            long index = Math.floorDiv(now, windowNanos);
            roll(c, index);
            double f = (double) (now - index * windowNanos) / windowNanos;
            return new Snapshot(c.previous, c.current, f, c.previous * (1.0 - f) + c.current);
        }
    }

    /** Avança as janelas: se andou 1 janela, a atual vira anterior; se andou 2+, tudo zera. */
    private static void roll(Counters c, long index) {
        if (index == c.index) return;
        c.previous = (index == c.index + 1) ? c.current : 0;
        c.current = 0;
        c.index = index;
    }

    /**
     * Quando a estimativa cai o suficiente para caber mais 1?
     * Resolve  anterior × (1 − f) + atual + 1 ≤ limite  para a fração f da janela.
     */
    private Duration retryAfter(Counters c, long now, long windowStart) {
        if (c.current + 1 <= limit && c.previous > 0) {
            // Ainda nesta janela: basta o peso da anterior diminuir.
            double f = 1.0 - (double) (limit - c.current - 1) / c.previous;
            long at = windowStart + (long) Math.ceil(f * windowNanos);
            return Duration.ofNanos(Math.max(1, at - now));
        }
        // A janela atual já está cheia sozinha: só na próxima, quando "atual" virar "anterior".
        double f = c.current == 0 ? 0 : Math.max(0, 1.0 - (double) (limit - 1) / c.current);
        long at = windowStart + windowNanos + (long) Math.ceil(f * windowNanos);
        return Duration.ofNanos(at - now);
    }

    @Override
    public long limit() {
        return limit;
    }

    @Override
    public String name() {
        return "Sliding counter";
    }
}
