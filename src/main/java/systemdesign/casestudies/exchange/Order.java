package systemdesign.casestudies.exchange;

/**
 * Uma ordem no livro. Preço em ticks (centavos), quantidade em ações.
 *
 * Os ponteiros {@code prev}/{@code next} fazem a ordem participar da fila FIFO do seu nível de preço
 * (lista duplamente encadeada intrusiva): com o índice por id, cancelar é O(1), sem procurar na fila.
 */
public final class Order {

    public enum Side { BUY, SELL }

    public enum Type { LIMIT, MARKET }

    final long id;
    final Side side;
    final Type type;
    final long price;          // ignorado em ordens a mercado
    final long qty;
    final int account;
    long remaining;
    long seq;                  // posição no log do sequenciador = prioridade de tempo

    PriceLevel level;
    Order prev, next;

    public Order(long id, Side side, Type type, long price, long qty, int account) {
        this.id = id;
        this.side = side;
        this.type = type;
        this.price = price;
        this.qty = qty;
        this.remaining = qty;
        this.account = account;
    }

    Order copyResting() {
        Order o = new Order(id, side, type, price, qty, account);
        o.remaining = remaining;
        o.seq = seq;
        return o;
    }
}
