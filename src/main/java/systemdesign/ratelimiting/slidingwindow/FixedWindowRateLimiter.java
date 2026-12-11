package systemdesign.ratelimiting.slidingwindow;

import systemdesign.ratelimiting.common.Clock;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.RateLimiter;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * FIXED WINDOW — a base de comparação (é o problema que o sliding window resolve).
 *
 * O tempo é fatiado em janelas alinhadas ao relógio: [0s,10s), [10s,20s), ...
 * Cada janela tem um contador; quando a janela vira, o contador zera.
 *
 * Problema da borda: 5 requisições em t=9,9s (fim da janela 0) + 5 em t=10,1s
 * (início da janela 1) = 10 requisições em 0,2s, com limite "5 por 10s".
 * Na pior das hipóteses, o cliente faz 2x o limite num intervalo curto.
 */
public final class FixedWindowRateLimiter implements RateLimiter {

    private static final class Window {
        long index;   // qual fatia do tempo: floor(agora / tamanhoDaJanela)
        long count;
    }

    private final int limit;
    private final long windowNanos;
    private final Clock clock;
    private final ConcurrentMap<String, Window> windows = new ConcurrentHashMap<>();

    public FixedWindowRateLimiter(int limit, Duration window, Clock clock) {
        this.limit = limit;
        this.windowNanos = window.toNanos();
        this.clock = clock;
    }

    @Override
    public Decision tryAcquire(String key) {
        Window w = windows.computeIfAbsent(key, k -> new Window());
        synchronized (w) {
            long now = clock.nanoTime();
            long index = Math.floorDiv(now, windowNanos);
            if (index != w.index) {          // virou a janela: zera tudo
                w.index = index;
                w.count = 0;
            }
            if (w.count < limit) {
                w.count++;
                return Decision.allow(limit - w.count);
            }
            long nextWindowStart = (index + 1) * windowNanos;
            return Decision.deny(0, Duration.ofNanos(nextWindowStart - now));
        }
    }

    @Override
    public long limit() {
        return limit;
    }

    @Override
    public String name() {
        return "Fixed window";
    }
}
