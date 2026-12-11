package systemdesign.ratelimiting.common;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Relógio controlado manualmente, usado na demo para simular a passagem do tempo.
 */
public final class FakeClock implements Clock {

    private final AtomicLong nanos = new AtomicLong();

    @Override
    public long nanoTime() {
        return nanos.get();
    }

    public void advance(Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    public double elapsedSeconds() {
        return nanos.get() / 1_000_000_000.0;
    }
}
