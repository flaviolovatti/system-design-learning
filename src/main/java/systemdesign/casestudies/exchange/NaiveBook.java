package systemdesign.casestudies.exchange;

import java.util.ArrayList;
import java.util.List;

/**
 * O livro mais simples possível: uma lista por lado, mantida em ordem de prioridade (preço, depois chegada).
 *
 * Inserir procura a posição andando pela lista; cancelar procura a ordem pelo id. Os dois são O(n) no número
 * de ordens no livro. Serve para duas coisas: referência independente (o {@link OrderBook} tem que produzir
 * exatamente os mesmos negócios) e linha de base para medir o custo das estruturas.
 */
public final class NaiveBook implements Book {

    private final List<Order> bids = new ArrayList<>();   // maior preço primeiro; no empate, quem chegou antes
    private final List<Order> asks = new ArrayList<>();   // menor preço primeiro; no empate, quem chegou antes
    long scanned;                                          // elementos percorridos (para comparar custos)

    @Override
    public void submit(Order o, Listener l) {
        List<Order> opposite = o.side == Order.Side.BUY ? asks : bids;
        while (o.remaining > 0 && !opposite.isEmpty()) {
            Order maker = opposite.get(0);
            scanned++;
            boolean crosses = o.type == Order.Type.MARKET
                    || (o.side == Order.Side.BUY ? o.price >= maker.price : o.price <= maker.price);
            if (!crosses) break;
            long q = Math.min(o.remaining, maker.remaining);
            maker.remaining -= q;
            o.remaining -= q;
            l.onTrade(maker.id, o.id, o.side, maker.price, q);
            if (maker.remaining == 0) opposite.remove(0);
        }
        if (o.remaining == 0) return;
        if (o.type == Order.Type.MARKET) {
            l.onCancel(o.id, o.remaining);
            o.remaining = 0;
            return;
        }
        List<Order> side = o.side == Order.Side.BUY ? bids : asks;
        int i = 0;
        while (i < side.size() && !(o.side == Order.Side.BUY ? o.price > side.get(i).price : o.price < side.get(i).price)) {
            i++;
            scanned++;
        }
        side.add(i, o);
        l.onRest(o.id, o.remaining);
    }

    @Override
    public boolean cancel(long id, Listener l) {
        for (List<Order> side : List.of(bids, asks)) {
            for (int i = 0; i < side.size(); i++) {
                scanned++;
                if (side.get(i).id == id) {
                    Order o = side.remove(i);
                    l.onCancel(id, o.remaining);
                    o.remaining = 0;
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public long steps() {
        return scanned;
    }

    @Override
    public long bestBid() {
        return bids.isEmpty() ? NO_BID : bids.get(0).price;
    }

    @Override
    public long bestAsk() {
        return asks.isEmpty() ? NO_ASK : asks.get(0).price;
    }

    @Override
    public int restingOrders() {
        return bids.size() + asks.size();
    }

    /** Mesmo hash do OrderBook: percorre lado a lado, nível a nível, na ordem da fila. */
    @Override
    public long hash() {
        long h = 0xcbf29ce484222325L;
        for (List<Order> side : List.of(bids, asks)) {
            h = OrderBook.mix(h, side == bids ? 1 : 2);
            long lastPrice = Long.MIN_VALUE;
            for (Order o : side) {
                if (o.price != lastPrice) {
                    h = OrderBook.mix(h, o.price);
                    lastPrice = o.price;
                }
                h = OrderBook.mix(OrderBook.mix(h, o.id), o.remaining);
            }
        }
        return h;
    }
}
