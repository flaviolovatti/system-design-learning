package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.List;

/**
 * Aging linear: a prioridade efetiva de uma mensagem é {@code bônus da classe + tempo esperado}. A classe
 * alta começa com {@code stepMs} de vantagem por nível; uma mensagem baixa que esperou {@code stepMs} a mais
 * que a alta empata e, esperando mais, passa à frente. Como dentro de cada classe a mais antiga tem a maior
 * prioridade efetiva, basta comparar as cabeças das filas: O(classes) por retirada, sem reordenar nada.
 * (É o mesmo que earliest deadline first com prazo = chegada + folga da classe.)
 */
public final class Aging implements Scheduler {

    private final ArrayDeque<Job>[] q;
    private final long stepMs;
    private int size;

    @SuppressWarnings("unchecked")
    public Aging(int classes, long stepMs) {
        this.stepMs = stepMs;
        q = new ArrayDeque[classes];
        for (int i = 0; i < classes; i++) {
            q[i] = new ArrayDeque<>();
        }
    }

    /** Prazo virtual: quanto menor, mais urgente. Classe 0 ganha (classes-1) × stepMs de vantagem. */
    long deadline(Job j) {
        return j.arrival() + (long) j.cls() * stepMs;
    }

    @Override
    public boolean offer(Job j, long now, List<Job> evicted) {
        q[j.cls()].add(j);
        size++;
        return true;
    }

    @Override
    public Job poll(long now) {
        int best = -1;
        for (int c = 0; c < q.length; c++) {
            Job h = q[c].peek();
            if (h == null) {
                continue;
            }
            if (best < 0) {
                best = c;
                continue;
            }
            Job b = q[best].peek();
            long dh = deadline(h), db = deadline(b);
            if (dh < db || (dh == db && h.seq() < b.seq())) {
                best = c;
            }
        }
        if (best < 0) {
            return null;
        }
        size--;
        return q[best].poll();
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public String name() {
        return "aging " + stepMs + " ms";
    }
}
