package systemdesign.casestudies.exchange;

/**
 * O motor de matching: uma máquina de estados determinística, de uma thread só, que aplica o log do
 * sequenciador em ordem. Mesmo log + mesmo estado inicial = mesmo resultado, em qualquer máquina.
 *
 * É isso que permite ter réplicas quentes (aplicam o mesmo log e chegam ao mesmo livro) e recuperar de um
 * snapshot (estado num seq + reaplicar o resto do log).
 */
final class Engine {

    final Book book;
    long applied;          // último seq aplicado

    Engine(Book book) {
        this.book = book;
    }

    void apply(Command c, Book.Listener l) {
        if (c.kind() == Command.Kind.NEW) {
            Order o = new Order(c.orderId(), c.side(), c.type(), c.price(), c.qty(), c.account());
            o.seq = c.seq();
            book.submit(o, l);
        } else {
            book.cancel(c.orderId(), l);
        }
        applied = c.seq();
    }
}
