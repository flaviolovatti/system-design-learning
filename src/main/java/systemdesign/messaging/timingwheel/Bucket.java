package systemdesign.messaging.timingwheel;

/**
 * Um bucket (slot) da roda: lista duplamente ligada de timers.
 * Inserir e remover são O(1): basta religar os vizinhos.
 */
final class Bucket {

    TimerTask head, tail;
    int size;
    /** Roda hierárquica: instante em que este bucket vence (−1 = vazio, fora da fila). */
    long expiration = -1;
    final int level;

    Bucket(int level) {
        this.level = level;
    }

    void add(TimerTask t) {
        t.bucket = this;
        t.prev = tail;
        t.next = null;
        if (tail != null) tail.next = t; else head = t;
        tail = t;
        size++;
    }

    void remove(TimerTask t) {
        if (t.prev != null) t.prev.next = t.next; else head = t.next;
        if (t.next != null) t.next.prev = t.prev; else tail = t.prev;
        t.prev = t.next = null;
        t.bucket = null;
        size--;
    }

    /** Esvazia o bucket e devolve a lista (para a roda hierárquica redistribuir). */
    TimerTask drain() {
        TimerTask first = head;
        head = tail = null;
        size = 0;
        return first;
    }
}
