package systemdesign.messaging.pubsub;

import java.util.ArrayDeque;

/**
 * Assinatura com fila própria (fan-out na escrita): o broker copia cada mensagem aceita pelo filtro.
 * A fila tem capacidade e uma política para quando enche — é ela que isola um assinante lento dos outros.
 */
public final class Subscription {

    public enum OverflowPolicy {
        /** guarda tudo (só retenção limita) */
        RETAIN,
        /** descarta a mais antiga para caber a nova */
        DROP_OLDEST,
        /** move para a DLQ mensagens mais velhas que maxAgeMs */
        EXPIRE_TO_DLQ
    }

    public final String name;
    public final Filter filter;
    public final int capacity;
    public final OverflowPolicy policy;
    public long maxAgeMs = Long.MAX_VALUE;

    public final ArrayDeque<Message> queue = new ArrayDeque<>();
    public long enqueued, delivered, dropped, deadLettered, storedBytes;

    public Subscription(String name, Filter filter, int capacity, OverflowPolicy policy) {
        this.name = name;
        this.filter = filter;
        this.capacity = capacity;
        this.policy = policy;
    }

    public boolean full() {
        return queue.size() >= capacity;
    }

    public void offer(Message m) {
        if (full() && policy == OverflowPolicy.DROP_OLDEST) {
            Message old = queue.pollFirst();
            storedBytes -= old.bytes();
            dropped++;
        }
        queue.addLast(m);
        storedBytes += m.bytes();
        enqueued++;
    }

    /** Expira para a DLQ o que passou de maxAgeMs (só na política EXPIRE_TO_DLQ). */
    public void expire(long now) {
        if (policy != OverflowPolicy.EXPIRE_TO_DLQ) return;
        while (!queue.isEmpty() && now - queue.peekFirst().publishedAt() > maxAgeMs) {
            storedBytes -= queue.pollFirst().bytes();
            deadLettered++;
        }
    }

    public Message poll() {
        Message m = queue.pollFirst();
        if (m != null) {
            storedBytes -= m.bytes();
            delivered++;
        }
        return m;
    }
}
