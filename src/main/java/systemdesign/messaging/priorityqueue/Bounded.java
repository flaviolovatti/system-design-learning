package systemdesign.messaging.priorityqueue;

import java.util.List;

/**
 * Limite de admissão em volta de outra política. Com um limite só, é o tail drop: fila cheia recusa quem
 * chega, seja qual for a classe. Com um limite por classe, cada classe tem a sua reserva de espaço e a
 * baixa não consegue ocupar o lugar da alta.
 */
public final class Bounded implements Scheduler {

    private final Scheduler inner;
    private final int[] caps;       // caps.length == 1: limite total; senão, um por classe
    private final int[] count;
    private final String name;

    public Bounded(Scheduler inner, String name, int... caps) {
        this.inner = inner;
        this.caps = caps.clone();
        this.count = new int[caps.length];
        this.name = name;
    }

    private int slot(Job j) {
        return caps.length == 1 ? 0 : j.cls();
    }

    @Override
    public boolean offer(Job j, long now, List<Job> evicted) {
        int s = slot(j);
        if (count[s] >= caps[s]) {
            return false;
        }
        count[s]++;
        return inner.offer(j, now, evicted);
    }

    @Override
    public Job poll(long now) {
        Job j = inner.poll(now);
        if (j != null) {
            count[slot(j)]--;
        }
        return j;
    }

    @Override
    public int size() {
        return inner.size();
    }

    @Override
    public String name() {
        return name;
    }
}
