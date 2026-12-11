package systemdesign.casestudies.exchange;

/** Um nível de preço: fila FIFO de ordens (quem chegou primeiro é executado primeiro) e a quantidade total. */
final class PriceLevel {

    final long price;
    Order head, tail;
    long total;
    int count;

    PriceLevel(long price) {
        this.price = price;
    }

    void append(Order o) {
        o.level = this;
        o.prev = tail;
        o.next = null;
        if (tail == null) head = o; else tail.next = o;
        tail = o;
        total += o.remaining;
        count++;
    }

    /** O(1): a ordem sabe quem são seus vizinhos. */
    void remove(Order o) {
        if (o.prev == null) head = o.next; else o.prev.next = o.next;
        if (o.next == null) tail = o.prev; else o.next.prev = o.prev;
        total -= o.remaining;
        count--;
        o.prev = o.next = null;
        o.level = null;
    }

    boolean isEmpty() {
        return head == null;
    }
}
