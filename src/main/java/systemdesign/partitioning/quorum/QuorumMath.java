package systemdesign.partitioning.quorum;

import java.util.Arrays;
import java.util.Random;

/**
 * Simulações de Monte Carlo para o que o QuorumStore não modela: TEMPO.
 *
 * Latência de cada réplica: 1 ms + exponencial de média 4 ms, e em 5% das vezes um soluço
 * extra de média 80 ms (GC, disco, rede). É uma distribuição com cauda longa, como a real.
 *
 *  - Latência do quórum: esperar K respostas de N é esperar a K-ésima mais rápida.
 *    K=1 corta a cauda; K=N herda a cauda da pior réplica.
 *
 *  - Probabilidade de leitura velha (ideia do PBS, "Probabilistically Bounded Staleness",
 *    Bailis et al.): a escrita é confirmada quando W réplicas aplicaram; as outras aplicam
 *    depois. Uma leitura logo em seguida pergunta às R mais rápidas. Se nenhuma delas já tinha
 *    aplicado a escrita, a leitura é velha. Com R + W > N isso é impossível; com R + W ≤ N,
 *    acontece com uma probabilidade que cai rápido com o tempo desde a escrita.
 */
final class QuorumMath {

    record Percentiles(double p50, double p99, double p999) {}

    static double latency(Random rng) {
        double l = 1 + exp(rng, 4);
        if (rng.nextDouble() < 0.05) l += exp(rng, 80);
        return l;
    }

    /** Distribuição de "esperar as K mais rápidas de N". */
    static Percentiles kthFastest(int n, int k, int trials, long seed) {
        Random rng = new Random(seed);
        double[] out = new double[trials];
        double[] s = new double[n];
        for (int t = 0; t < trials; t++) {
            for (int i = 0; i < n; i++) s[i] = latency(rng);
            Arrays.sort(s);
            out[t] = s[k - 1];
        }
        Arrays.sort(out);
        return new Percentiles(out[trials / 2], out[(int) (trials * 0.99)], out[(int) (trials * 0.999)]);
    }

    /** Fração de leituras que não veem uma escrita confirmada {@code gapMs} antes. */
    static double staleProbability(int n, int r, int w, double gapMs, int trials, long seed) {
        Random rng = new Random(seed);
        int stale = 0;
        double[] applied = new double[n], ack = new double[n], readRtt = new double[n], reqArrive = new double[n];
        for (int t = 0; t < trials; t++) {
            for (int i = 0; i < n; i++) {
                applied[i] = latency(rng) / 2;                       // a escrita chega à réplica i
                ack[i] = applied[i] + latency(rng) / 2;              // a confirmação volta ao coordenador
            }
            double[] acks = ack.clone();
            Arrays.sort(acks);
            double committed = acks[w - 1];                          // confirmada com W respostas
            double readStart = committed + gapMs;

            Integer[] order = new Integer[n];
            for (int j = 0; j < n; j++) {
                order[j] = j;
                reqArrive[j] = latency(rng) / 2;                     // o pedido de leitura chega à réplica j
                readRtt[j] = reqArrive[j] + latency(rng) / 2;        // e a resposta volta
            }
            Arrays.sort(order, (a, b) -> Double.compare(readRtt[a], readRtt[b]));
            boolean fresh = false;
            for (int k = 0; k < r; k++) {                            // as R mais rápidas respondem
                int j = order[k];
                if (applied[j] <= readStart + reqArrive[j]) { fresh = true; break; }
            }
            if (!fresh) stale++;
        }
        return (double) stale / trials;
    }

    private static double exp(Random rng, double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }
}
