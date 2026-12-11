package systemdesign.messaging.timingwheel;

/**
 * Um timer agendado: "rode {@code action} no instante {@code deadline}".
 *
 * Os campos de ligação (prev/next/bucket) deixam a timing wheel remover o timer da lista do seu
 * bucket em O(1), sem procurar. O {@code heapIndex} faz o mesmo para o heap: saber onde o timer está
 * permite cancelar em O(log n) em vez de varrer o heap (é o que o ScheduledThreadPoolExecutor do Java faz).
 */
final class TimerTask {

    final long id;
    final long deadline;
    final Runnable action;
    boolean cancelled;
    boolean fired;
    long firedAt = -1;

    // timing wheel: lista duplamente ligada do bucket
    TimerTask prev, next;
    Bucket bucket;
    long rounds;            // roda simples: quantas voltas do ponteiro faltam

    // heap
    int heapIndex = -1;

    TimerTask(long id, long deadline, Runnable action) {
        this.id = id;
        this.deadline = deadline;
        this.action = action;
    }

    void fire(long now) {
        fired = true;
        firedAt = now;
        if (action != null) action.run();
    }
}
