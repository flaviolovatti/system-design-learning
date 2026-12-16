package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Prioridade estrita com buffer compartilhado e expulsão: com a fila cheia, uma mensagem que chega expulsa
 * a mais nova da classe mais baixa presente, se essa classe for pior que a dela; senão, é recusada.
 * A classe alta usa o buffer inteiro quando precisa, e a baixa ocupa a sobra quando não.
 */
public final class PushOut implements Scheduler {

    private final ArrayDeque<Job>[] q;
    private final int cap;
    private int size;

    @SuppressWarnings("unchecked")
    public PushOut(int classes, int cap) {
        this.cap = cap;
        q = new ArrayDeque[classes];
        for (int i = 0; i < classes; i++) {
            q[i] = new ArrayDeque<>();
        }
    }

    @Override
    public boolean offer(Job j, long now, List<Job> evicted) {
        if (size >= cap) {
            int worst = q.length - 1;
            while (worst >= 0 && q[worst].isEmpty()) {
                worst--;
            }
            if (worst <= j.cls()) {
                return false;                       // ninguém pior para expulsar
            }
            evicted.add(q[worst].pollLast());       // a mais nova da pior classe: a que menos esperou
            size--;
        }
        q[j.cls()].add(j);
        size++;
        return true;
    }

    @Override
    public Job poll(long now) {
        for (ArrayDeque<Job> c : q) {
            if (!c.isEmpty()) {
                size--;
                return c.poll();
            }
        }
        return null;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public String name() {
        return "estrita + expulsão (" + cap + ")";
    }
}
