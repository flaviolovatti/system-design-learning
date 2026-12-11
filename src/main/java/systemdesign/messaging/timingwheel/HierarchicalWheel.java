package systemdesign.messaging.timingwheel;

import java.util.PriorityQueue;

/**
 * Timing wheel hierárquica, como a do Kafka (o "purgatório" que guarda requisições esperando um prazo).
 *
 * Como um relógio: uma roda de milissegundos, uma de "dezenas de milissegundos", outra de segundos...
 * Cada nível tem {@code wheelSize} buckets e um tick {@code wheelSize} vezes maior que o do nível de
 * baixo. Um prazo distante entra numa roda de cima, com pouca precisão; quando o bucket dela vence,
 * os timers descem (cascata) para rodas mais finas, até dispararem no nível 0.
 *
 * O truque do Kafka contra ticks vazios: só os buckets NÃO vazios entram numa fila de prioridade
 * (DelayQueue) ordenada pelo vencimento. O relógio pula direto para o próximo bucket que vence,
 * em vez de visitar cada milissegundo. O custo vira O(log de buckets ocupados) por bucket, não por tick.
 *
 * Com 4 níveis de 20 buckets e tick de 1 ms, cobre 20 × 20 × 20 × 20 ms = 160 s usando 80 buckets,
 * contra 160.000 buckets de uma roda simples com o mesmo tick e o mesmo alcance.
 */
final class HierarchicalWheel implements TimerService {

    private final class Level {
        final long tick;
        final long interval;
        final int depth;
        final Bucket[] buckets;
        long currentTime;
        Level overflow;

        Level(long tick, long startMs, int depth) {
            this.tick = tick;
            this.interval = tick * wheelSize;
            this.depth = depth;
            this.buckets = new Bucket[wheelSize];
            for (int i = 0; i < wheelSize; i++) buckets[i] = new Bucket(depth);
            this.currentTime = startMs - (startMs % tick);
            levels = Math.max(levels, depth + 1);
        }

        /** Devolve false se o timer já venceu (o chamador dispara). */
        boolean add(TimerTask t) {
            if (t.deadline < currentTime + tick) return false;
            if (t.deadline < currentTime + interval) {
                long virtualId = t.deadline / tick;
                Bucket b = buckets[(int) (virtualId % wheelSize)];
                b.add(t);
                ops++;
                long exp = virtualId * tick;
                if (b.expiration != exp) {          // bucket passou a vencer num instante novo: entra na fila
                    b.expiration = exp;
                    queue.add(b);
                }
                if (depth > 0) placedAbove++;
                return true;
            }
            if (overflow == null) overflow = new Level(interval, currentTime, depth + 1);
            return overflow.add(t);
        }

        void advance(long time) {
            if (time >= currentTime + tick) {
                currentTime = time - (time % tick);
                if (overflow != null) overflow.advance(currentTime);
            }
        }
    }

    private final int wheelSize;
    private final Level root;
    private final PriorityQueue<Bucket> queue;
    private long ops, bucketPolls, cascades, placedAbove;
    private int levels, size;

    HierarchicalWheel(long tickMs, int wheelSize, long startMs) {
        this.wheelSize = wheelSize;
        this.queue = new PriorityQueue<>((x, y) -> {
            ops++;
            return Long.compare(x.expiration, y.expiration);
        });
        this.root = new Level(tickMs, startMs, 0);
    }

    public TimerTask schedule(long id, long deadline, Runnable action) {
        TimerTask t = new TimerTask(id, deadline, action);
        size++;
        if (!root.add(t)) {
            size--;
            t.fire(root.currentTime);
        }
        return t;
    }

    public void cancel(TimerTask t) {
        if (t.cancelled || t.fired) return;
        t.cancelled = true;
        if (t.bucket != null) {
            t.bucket.remove(t);       // O(1); o bucket pode ficar vazio na fila e sai quando vencer
            size--;
        }
        ops++;
    }

    public void advanceTo(long now) {
        while (!queue.isEmpty()) {
            ops++;
            Bucket b = queue.peek();
            if (b.expiration > now) break;
            queue.poll();
            bucketPolls++;
            root.advance(b.expiration);
            b.expiration = -1;
            TimerTask t = b.drain();
            while (t != null) {
                TimerTask next = t.next;
                t.prev = t.next = null;
                t.bucket = null;
                ops++;
                if (!root.add(t)) {
                    size--;
                    t.fire(now);
                } else {
                    cascades++;                 // desceu para uma roda mais fina
                }
                t = next;
            }
        }
        root.advance(now);
    }

    /** Quando vence o próximo bucket ocupado (−1 se não há nenhum): até lá, a thread do timer pode dormir. */
    long nextExpiration() {
        return queue.isEmpty() ? -1 : queue.peek().expiration;
    }

    public int size() {
        return size;
    }

    public long ops() {
        return ops;
    }

    long bucketPolls() {
        return bucketPolls;
    }

    long cascades() {
        return cascades;
    }

    long placedAbove() {
        return placedAbove;
    }

    int levels() {
        return levels;
    }

    int totalBuckets() {
        return levels * wheelSize;
    }

    public String name() {
        return "roda hierárquica (" + wheelSize + " por nível)";
    }
}
