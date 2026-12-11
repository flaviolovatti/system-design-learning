package systemdesign.messaging.timingwheel;

/**
 * Timing wheel simples (como o HashedWheelTimer do Netty): um array circular de {@code slots}
 * buckets e um ponteiro que anda um bucket a cada {@code tickMs}.
 *
 *  - Agendar: o prazo vira um número de tick; o bucket é esse número módulo slots. O(1).
 *  - Cancelar: tira o timer da lista do bucket. O(1).
 *  - A cada tick: o ponteiro avança e o bucket da vez é varrido. Quem tem rounds = 0 dispara;
 *    os outros (prazo além de uma volta inteira) só têm rounds decrementado.
 *
 * Preço: precisão de um tick (o timer dispara no primeiro tick depois do prazo) e trabalho em todo
 * tick, mesmo quando não há nada para disparar. Prazos muito maiores que uma volta fazem o mesmo
 * timer ser visitado várias vezes (uma por volta).
 */
final class SimpleWheel implements TimerService {

    private final long tickMs;
    private final Bucket[] buckets;
    private long currentTick;        // último tick já processado
    private long ops, tickVisits, entryVisits;
    private int size;

    SimpleWheel(long tickMs, int slots) {
        this.tickMs = tickMs;
        this.buckets = new Bucket[slots];
        for (int i = 0; i < slots; i++) buckets[i] = new Bucket(0);
    }

    public TimerTask schedule(long id, long deadline, Runnable action) {
        TimerTask t = new TimerTask(id, deadline, action);
        long absTick = Math.max(ceilDiv(deadline, tickMs), currentTick + 1);
        long delta = absTick - currentTick;
        t.rounds = (delta - 1) / buckets.length;
        buckets[(int) (absTick % buckets.length)].add(t);
        size++;
        ops++;
        return t;
    }

    public void cancel(TimerTask t) {
        if (t.cancelled || t.fired) return;
        t.cancelled = true;
        if (t.bucket != null) {
            t.bucket.remove(t);
            size--;
        }
        ops++;
    }

    public void advanceTo(long now) {
        while ((currentTick + 1) * tickMs <= now) {
            currentTick++;
            tickVisits++;
            ops++;
            Bucket b = buckets[(int) (currentTick % buckets.length)];
            TimerTask t = b.head;
            while (t != null) {
                TimerTask next = t.next;
                entryVisits++;
                ops++;
                if (t.rounds == 0) {
                    b.remove(t);
                    size--;
                    t.fire(currentTick * tickMs);
                } else {
                    t.rounds--;
                }
                t = next;
            }
        }
    }

    private static long ceilDiv(long a, long b) {
        return -Math.floorDiv(-a, b);
    }

    public int size() {
        return size;
    }

    public long ops() {
        return ops;
    }

    long tickVisits() {
        return tickVisits;
    }

    long entryVisits() {
        return entryVisits;
    }

    int buckets() {
        return buckets.length;
    }

    public String name() {
        return "roda simples (" + buckets.length + " × " + tickMs + " ms)";
    }
}
