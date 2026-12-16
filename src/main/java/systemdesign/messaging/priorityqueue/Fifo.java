package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.List;

/** Uma fila só, por ordem de chegada: ignora a prioridade. A linha de base. */
public final class Fifo implements Scheduler {

    private final ArrayDeque<Job> q = new ArrayDeque<>();

    @Override
    public boolean offer(Job j, long now, List<Job> evicted) {
        return q.add(j);
    }

    @Override
    public Job poll(long now) {
        return q.poll();
    }

    @Override
    public int size() {
        return q.size();
    }

    @Override
    public String name() {
        return "FIFO";
    }
}
