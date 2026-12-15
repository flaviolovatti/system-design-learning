package systemdesign.casestudies.exchange;

/** O que um livro de ofertas precisa saber fazer. Duas implementações: {@link OrderBook} e {@link NaiveBook}. */
public interface Book {

    long NO_BID = Long.MIN_VALUE, NO_ASK = Long.MAX_VALUE;

    /** Eventos do matching. Primitivos de propósito: o caminho quente não precisa alocar nada. */
    interface Listener {
        void onTrade(long makerId, long takerId, Order.Side takerSide, long price, long qty);

        default void onRest(long id, long remaining) {
        }

        /** Sobra cancelada: ordem a mercado sem contraparte suficiente, ou cancelamento pedido. */
        default void onCancel(long id, long qty) {
        }
    }

    Listener NONE = (m, t, s, p, q) -> { };

    void submit(Order o, Listener l);

    boolean cancel(long id, Listener l);

    long bestBid();

    long bestAsk();

    int restingOrders();

    /** Hash do estado inteiro (preços, filas na ordem, quantidades): duas cópias iguais têm o mesmo hash. */
    long hash();

    /** Elementos visitados até agora (níveis, nós da árvore, ordens): o custo contado, não cronometrado. */
    long steps();
}
