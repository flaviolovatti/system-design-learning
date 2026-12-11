package systemdesign.casestudies.ticketing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Pista sem lugar marcado: 20 mil ingressos são só um número. "Comprar" é um decremento atômico:
 *   UPDATE estoque SET restantes = restantes - 1 WHERE setor = 'pista' AND restantes > 0
 *
 * O decremento é seguro, mas a linha fica travada até o COMMIT (aqui, 2 ms). Uma linha só aceita ~500 compras por
 * segundo, não importa quantos servidores a aplicação tenha. Dividir o estoque em N sub-contadores (linhas
 * diferentes, ou chaves diferentes no Redis) multiplica a vazão por N. O preço: quando um sub-contador zera, o
 * comprador tenta outro. Como cada pedido sorteia um, eles esvaziam quase juntos e quem compra raramente tenta mais
 * de um; o custo fica para quem chega depois do fim, que varre os N antes de saber que esgotou (a menos que haja um
 * aviso global de "esgotado"). E saber "quantos restam" exige ler os N.
 */
final class ShardedCounter {

    record Result(int shards, int sold, double soldOutS, double p50Ms, double p99Ms, double triesPerSale,
                  double triesLastThousand, double triesPerSoldOutAnswer, int oversold) {
    }

    static final double LOCK_MS = 2, HALF_RTT = 0.5;

    private ShardedCounter() {
    }

    /** {@code requests} chegam a {@code ratePerS} por segundo (Poisson) atrás de {@code tickets} ingressos. */
    static Result run(int shards, int tickets, int requests, double ratePerS, long seed) {
        Random rnd = new Random(seed);
        EventLoop loop = new EventLoop();
        int[] remaining = new int[shards];
        for (int i = 0; i < shards; i++) remaining[i] = tickets / shards + (i < tickets % shards ? 1 : 0);
        double[] busyUntil = new double[shards];
        int[] sold = {0};
        double[] soldOutAt = {Double.NaN};
        List<Double> latencies = new ArrayList<>();
        List<Integer> triesOfLast = new ArrayList<>();
        long[] saleTries = {0}, failTries = {0}, fails = {0};

        double t = 0;
        for (int r = 0; r < requests; r++) {
            t += -Math.log(1 - rnd.nextDouble()) / ratePerS * 1000;
            double arrive = t;
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < shards; i++) order.add(i);
            Collections.shuffle(order, rnd);
            int[] attempt = {0};
            Runnable[] tryNext = new Runnable[1];
            tryNext[0] = () -> {
                int shard = order.get(attempt[0]++);
                double start = Math.max(loop.now, busyUntil[shard]);    // fila na linha travada
                double finish = start + LOCK_MS;
                busyUntil[shard] = finish;
                boolean ok = remaining[shard] > 0;
                if (ok) remaining[shard]--;
                loop.at(finish + HALF_RTT, () -> {
                    if (ok) {
                        saleTries[0] += attempt[0];
                        sold[0]++;
                        latencies.add(loop.now - arrive);
                        if (sold[0] == tickets) soldOutAt[0] = loop.now / 1000;
                        if (sold[0] > tickets - 1000) triesOfLast.add(attempt[0]);
                    } else if (attempt[0] < shards) {
                        loop.after(HALF_RTT, tryNext[0]);               // este sub-contador zerou: tenta outro
                    } else {
                        fails[0]++;                                     // todos vazios: só agora sabe que esgotou
                        failTries[0] += attempt[0];
                    }
                });
            };
            loop.at(arrive + HALF_RTT, tryNext[0]);
        }
        loop.run();
        Collections.sort(latencies);
        int oversold = 0;
        for (int rem : remaining) if (rem < 0) oversold -= rem;
        return new Result(shards, sold[0], soldOutAt[0], SameSeatRace.pct(latencies, 0.5), SameSeatRace.pct(latencies, 0.99),
                (double) saleTries[0] / Math.max(1, sold[0]), triesOfLast.stream().mapToInt(Integer::intValue).average().orElse(0),
                fails[0] == 0 ? 0 : (double) failTries[0] / fails[0], oversold);
    }
}
