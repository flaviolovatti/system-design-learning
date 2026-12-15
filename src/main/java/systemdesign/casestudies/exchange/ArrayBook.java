package systemdesign.casestudies.exchange;

/**
 * Livro com um array de níveis indexado pelo preço em ticks, como fazem os motores de baixa latência.
 *
 * Ações negociam numa faixa estreita de preços, então um array cobrindo a faixa inteira cabe na memória:
 * achar o nível de um preço é O(1), sem árvore e sem objeto de chave. O melhor preço é guardado num índice;
 * quando o nível esvazia, o índice anda até o próximo nível não vazio (normalmente logo ali).
 * Ordens por id num array (ids são densos), em vez de um HashMap com chaves Long.
 *
 * Mesma semântica (e mesmo hash) do {@link OrderBook}: as duas implementações têm que concordar sempre.
 */
public final class ArrayBook implements Book {

    private final PriceLevel[] levels;
    private int bestBid = -1, bestAsk;          // índices; bestAsk = levels.length quando não há venda
    private Order[] byId = new Order[1 << 16];
    private int resting;
    long steps;                                   // elementos visitados: nível acessado, ordem tocada, posição varrida

    public ArrayBook(int maxTicks) {
        levels = new PriceLevel[maxTicks];
        bestAsk = maxTicks;
    }

    @Override
    public void submit(Order o, Listener l) {
        if (o.side == Order.Side.BUY) {
            while (o.remaining > 0 && bestAsk < levels.length && (o.type == Order.Type.MARKET || o.price >= bestAsk)) {
                consume(levels[bestAsk], o, l);
                if (levels[bestAsk].isEmpty()) bestAsk = nextAsk(bestAsk + 1);
            }
        } else {
            while (o.remaining > 0 && bestBid >= 0 && (o.type == Order.Type.MARKET || o.price <= bestBid)) {
                consume(levels[bestBid], o, l);
                if (levels[bestBid].isEmpty()) bestBid = nextBid(bestBid - 1);
            }
        }
        if (o.remaining == 0) return;
        if (o.type == Order.Type.MARKET) {
            l.onCancel(o.id, o.remaining);
            o.remaining = 0;
            return;
        }
        int p = (int) o.price;
        steps += 2;                                // nível pelo preço + posição por id
        if (levels[p] == null) levels[p] = new PriceLevel(p);
        levels[p].append(o);
        if (o.side == Order.Side.BUY) bestBid = Math.max(bestBid, p); else bestAsk = Math.min(bestAsk, p);
        put(o);
        resting++;
        l.onRest(o.id, o.remaining);
    }

    private void consume(PriceLevel level, Order taker, Listener l) {
        while (taker.remaining > 0 && level.head != null) {
            Order maker = level.head;
            steps++;
            long q = Math.min(taker.remaining, maker.remaining);
            maker.remaining -= q;
            taker.remaining -= q;
            level.total -= q;
            l.onTrade(maker.id, taker.id, taker.side, level.price, q);
            if (maker.remaining == 0) {
                level.remove(maker);
                byId[(int) maker.id] = null;
                resting--;
            }
        }
    }

    private int nextAsk(int from) {
        for (int i = from; i < levels.length; i++) { steps++; if (levels[i] != null && !levels[i].isEmpty()) return i; }
        return levels.length;
    }

    private int nextBid(int from) {
        for (int i = from; i >= 0; i--) { steps++; if (levels[i] != null && !levels[i].isEmpty()) return i; }
        return -1;
    }

    private void put(Order o) {
        int id = (int) o.id;
        if (id >= byId.length) {
            Order[] bigger = new Order[Math.max(byId.length * 2, id + 1)];
            System.arraycopy(byId, 0, bigger, 0, byId.length);
            byId = bigger;
        }
        byId[id] = o;
    }

    @Override
    public boolean cancel(long id, Listener l) {
        steps++;
        if (id >= byId.length || byId[(int) id] == null) return false;
        Order o = byId[(int) id];
        byId[(int) id] = null;
        resting--;
        PriceLevel level = o.level;
        long left = o.remaining;
        level.remove(o);
        int p = (int) level.price;
        if (level.isEmpty()) {
            if (o.side == Order.Side.BUY && p == bestBid) bestBid = nextBid(p - 1);
            if (o.side == Order.Side.SELL && p == bestAsk) bestAsk = nextAsk(p + 1);
        }
        o.remaining = 0;
        l.onCancel(id, left);
        return true;
    }

    @Override
    public long steps() {
        return steps;
    }

    @Override
    public long bestBid() {
        return bestBid < 0 ? NO_BID : bestBid;
    }

    @Override
    public long bestAsk() {
        return bestAsk >= levels.length ? NO_ASK : bestAsk;
    }

    @Override
    public int restingOrders() {
        return resting;
    }

    @Override
    public long hash() {
        long h = 0xcbf29ce484222325L;
        h = OrderBook.mix(h, 1);
        for (int i = bestBid; i >= 0; i--) h = level(h, levels[i]);
        h = OrderBook.mix(h, 2);
        for (int i = Math.max(bestAsk, 0); i < levels.length; i++) h = level(h, levels[i]);
        return h;
    }

    private static long level(long h, PriceLevel lv) {
        if (lv == null || lv.isEmpty()) return h;
        h = OrderBook.mix(h, lv.price);
        for (Order o = lv.head; o != null; o = o.next) h = OrderBook.mix(OrderBook.mix(h, o.id), o.remaining);
        return h;
    }
}
