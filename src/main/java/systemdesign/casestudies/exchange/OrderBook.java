package systemdesign.casestudies.exchange;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Livro de ofertas com prioridade preço-tempo.
 *
 *  - Compras (bids) num mapa ordenado do maior preço para o menor; vendas (asks) do menor para o maior.
 *    O melhor preço é a primeira chave: O(log P), com P níveis de preço.
 *  - Cada nível é uma fila FIFO ({@link PriceLevel}): no mesmo preço, quem chegou primeiro é executado primeiro.
 *  - Um índice id → ordem permite cancelar em O(1), sem procurar a ordem nas filas.
 *
 * Uma ordem que chega e cruza o melhor preço do outro lado é executada contra as ordens que estão no livro
 * (makers), do melhor preço para o pior e, em cada nível, da mais antiga para a mais nova. O preço do negócio
 * é sempre o do maker. A sobra de uma ordem limitada fica no livro; a sobra de uma ordem a mercado é cancelada.
 */
public final class OrderBook implements Book {

    final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    final Map<Long, Order> byId = new HashMap<>();
    /** Em leilão (mercado parado), as ordens entram no livro sem casar, e o livro pode ficar cruzado. */
    boolean halted;
    /** Elementos visitados: cada busca no mapa conta a altura da árvore (~log2 do número de níveis), cada ordem tocada conta 1. */
    long steps;

    private static long depth(TreeMap<Long, PriceLevel> m) {
        return 64 - Long.numberOfLeadingZeros(m.size() + 1L);
    }

    @Override
    public void submit(Order o, Listener l) {
        if (!halted) match(o, l);
        if (o.remaining == 0) return;
        if (o.type == Order.Type.MARKET) {         // a mercado: o que não casou na hora é cancelado (no leilão, tudo)
            l.onCancel(o.id, o.remaining);
            o.remaining = 0;
            return;
        }
        rest(o, l);
    }

    private void match(Order taker, Listener l) {
        TreeMap<Long, PriceLevel> opposite = taker.side == Order.Side.BUY ? asks : bids;
        while (taker.remaining > 0 && !opposite.isEmpty()) {
            steps += depth(opposite);
            PriceLevel level = opposite.firstEntry().getValue();
            if (!crosses(taker, level.price)) break;
            while (taker.remaining > 0 && level.head != null) {
                Order maker = level.head;                          // a mais antiga do melhor preço
                steps++;
                long q = Math.min(taker.remaining, maker.remaining);
                maker.remaining -= q;
                taker.remaining -= q;
                level.total -= q;
                l.onTrade(maker.id, taker.id, taker.side, level.price, q);
                if (maker.remaining == 0) {
                    level.remove(maker);
                    byId.remove(maker.id);
                }
            }
            if (level.isEmpty()) { steps += depth(opposite); opposite.pollFirstEntry(); }
        }
    }

    private static boolean crosses(Order taker, long makerPrice) {
        if (taker.type == Order.Type.MARKET) return true;
        return taker.side == Order.Side.BUY ? taker.price >= makerPrice : taker.price <= makerPrice;
    }

    private void rest(Order o, Listener l) {
        TreeMap<Long, PriceLevel> side = o.side == Order.Side.BUY ? bids : asks;
        steps += depth(side) + 1;                                  // achar o nível + o índice por id
        side.computeIfAbsent(o.price, PriceLevel::new).append(o);
        byId.put(o.id, o);
        l.onRest(o.id, o.remaining);
    }

    @Override
    public boolean cancel(long id, Listener l) {
        steps++;                                                   // índice por id
        Order o = byId.remove(id);
        if (o == null) return false;                               // já executada ou cancelada
        PriceLevel level = o.level;
        long left = o.remaining;
        level.remove(o);
        if (level.isEmpty()) { TreeMap<Long, PriceLevel> s = o.side == Order.Side.BUY ? bids : asks; steps += depth(s); s.remove(level.price); }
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
        return bids.isEmpty() ? NO_BID : bids.firstKey();
    }

    @Override
    public long bestAsk() {
        return asks.isEmpty() ? NO_ASK : asks.firstKey();
    }

    @Override
    public int restingOrders() {
        return byId.size();
    }

    @Override
    public long hash() {
        long h = 0xcbf29ce484222325L;
        for (TreeMap<Long, PriceLevel> side : List.of(bids, asks)) {
            h = mix(h, side == bids ? 1 : 2);
            for (PriceLevel lv : side.values()) {
                h = mix(h, lv.price);
                for (Order o = lv.head; o != null; o = o.next) h = mix(mix(h, o.id), o.remaining);
            }
        }
        return h;
    }

    static long mix(long h, long v) {
        h ^= v;
        h *= 0x100000001b3L;
        return h ^ (h >>> 29);
    }

    /** Verifica as invariantes estruturais. Devolve uma descrição do problema, ou null se está tudo certo. */
    String checkInvariants() {
        if (!halted && bestBid() >= bestAsk()) return "livro cruzado: " + bestBid() + " >= " + bestAsk();
        int n = 0;
        for (TreeMap<Long, PriceLevel> side : List.of(bids, asks)) {
            for (PriceLevel lv : side.values()) {
                if (lv.isEmpty()) return "nível vazio esquecido em " + lv.price;
                long sum = 0;
                long lastSeq = Long.MIN_VALUE;
                for (Order o = lv.head; o != null; o = o.next) {
                    if (o.remaining <= 0) return "ordem sem saldo no livro: " + o.id;
                    if (o.seq < lastSeq) return "fila fora da ordem de chegada no nível " + lv.price;
                    lastSeq = o.seq;
                    sum += o.remaining;
                    n++;
                }
                if (sum != lv.total) return "total do nível " + lv.price + " não bate";
            }
        }
        return n == byId.size() ? null : "índice por id com " + byId.size() + " para " + n + " ordens";
    }

    // ---------- snapshot ----------

    /** Cópia das ordens em repouso, na ordem de prioridade (nível a nível, fila a fila). */
    List<Order> snapshot() {
        List<Order> out = new ArrayList<>(byId.size());
        for (TreeMap<Long, PriceLevel> side : List.of(bids, asks)) {
            for (PriceLevel lv : side.values()) for (Order o = lv.head; o != null; o = o.next) out.add(o.copyResting());
        }
        return out;
    }

    static OrderBook restore(List<Order> snapshot) {
        OrderBook b = new OrderBook();
        for (Order o : snapshot) b.rest(o.copyResting(), NONE);    // reinserir na mesma ordem recria as mesmas filas
        return b;
    }

    // ---------- leilão ----------

    /** Resultado de um leilão de reabertura. */
    record Auction(long price, long volume, long buyAtPrice, long sellAtPrice) {
    }

    /**
     * Calcula o preço de leilão: o que executa o maior volume; no empate, o de menor desequilíbrio entre
     * compra e venda; depois, o mais perto da referência. Executa tudo a esse preço único e reabre o mercado.
     */
    Auction uncross(long reference, Listener l) {
        List<Long> prices = new ArrayList<>(bids.keySet());
        prices.addAll(asks.keySet());
        Collections.sort(prices);
        long bestP = reference, bestVol = 0, bestImb = Long.MAX_VALUE, bestBuy = 0, bestSell = 0;
        for (long p : prices) {
            long buy = 0, sell = 0;
            for (PriceLevel lv : bids.headMap(p, true).values()) buy += lv.total;       // compradores que aceitam p (preço ≥ p: bids em ordem decrescente)
            for (PriceLevel lv : asks.headMap(p, true).values()) sell += lv.total;      // vendedores que aceitam p (preço ≤ p)
            long vol = Math.min(buy, sell), imb = Math.abs(buy - sell);
            boolean better = vol > bestVol || (vol == bestVol && vol > 0 && (imb < bestImb
                    || (imb == bestImb && Math.abs(p - reference) < Math.abs(bestP - reference))));
            if (better) { bestP = p; bestVol = vol; bestImb = imb; bestBuy = buy; bestSell = sell; }
        }
        long left = bestVol;
        while (left > 0) {
            PriceLevel b = bids.firstEntry().getValue(), a = asks.firstEntry().getValue();
            Order buy = b.head, sell = a.head;
            long q = Math.min(left, Math.min(buy.remaining, sell.remaining));
            Order maker = buy.seq < sell.seq ? buy : sell, taker = maker == buy ? sell : buy;
            l.onTrade(maker.id, taker.id, taker.side, bestP, q);
            for (Order o : List.of(buy, sell)) {
                o.remaining -= q;
                o.level.total -= q;
                if (o.remaining == 0) {
                    PriceLevel lv = o.level;
                    lv.remove(o);
                    byId.remove(o.id);
                    if (lv.isEmpty()) (o.side == Order.Side.BUY ? bids : asks).remove(lv.price);
                }
            }
            left -= q;
        }
        halted = false;
        return new Auction(bestP, bestVol, bestBuy, bestSell);
    }
}
