package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Prioridade estrita: uma fila FIFO por classe; sempre serve a classe mais alta que tiver mensagem.
 * A classe baixa só anda quando todas as de cima estão vazias.
 */
public final class StrictPriority implements Scheduler {

    private final ArrayDeque<Job>[] q;
    private int size;

    @SuppressWarnings("unchecked")
    public StrictPriority(int classes) {
        q = new ArrayDeque[classes];
        for (int i = 0; i < classes; i++) {
            q[i] = new ArrayDeque<>();
        }
    }

    @Override
    public boolean offer(Job j, long now, List<Job> evicted) {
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
        return "estrita";
    }
}
