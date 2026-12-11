package systemdesign.casestudies.exchange;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Fluxo sintético de ordens para uma ação negociada perto de R$ 10,00 (preço em centavos).
 *
 *  - o preço "justo" anda ±1 centavo de vez em quando (passeio aleatório);
 *  - 72% ordens limitadas: a maioria passiva (compra abaixo, venda acima do justo, a até 30 centavos),
 *    15% delas agressivas (cruzam o justo e casam na hora);
 *  - 8% ordens a mercado; 20% cancelamentos de ordens recentes (algumas já foram executadas: viram no-op).
 */
final class Workload {

    static final long START = 1000;   // R$ 10,00

    static List<Command> generate(int n, long seed) {
        Random rnd = new Random(seed);
        List<Command> out = new ArrayList<>(n);
        long mid = START, nextId = 1;
        long[] recent = new long[4096];
        int recentCount = 0;
        for (int i = 0; i < n; i++) {
            if (rnd.nextInt(20) == 0) mid = Math.max(500, Math.min(3000, mid + (rnd.nextBoolean() ? 1 : -1)));
            int r = rnd.nextInt(100);
            if (r < 20 && recentCount > 0) {
                long id = recent[rnd.nextInt(Math.min(recentCount, recent.length))];
                out.add(Command.cancel(i + 1, id));
                continue;
            }
            Order.Side side = rnd.nextBoolean() ? Order.Side.BUY : Order.Side.SELL;
            long qty = 100L * (1 + rnd.nextInt(10));
            int account = rnd.nextInt(500);
            long id = nextId++;
            if (r < 28) {
                out.add(Command.order(i + 1, id, side, Order.Type.MARKET, 0, qty, account));
            } else {
                long offset = Math.min(30, (long) (-Math.log(1 - rnd.nextDouble()) * 6));
                boolean aggressive = rnd.nextInt(100) < 15;
                long price = side == Order.Side.BUY
                        ? (aggressive ? mid + rnd.nextInt(6) : mid - 1 - offset)
                        : (aggressive ? mid - rnd.nextInt(6) : mid + 1 + offset);
                out.add(Command.order(i + 1, id, side, Order.Type.LIMIT, price, qty, account));
            }
            recent[recentCount++ % recent.length] = id;
        }
        return out;
    }
}
