package systemdesign.partitioning.gossip;

import java.util.ArrayDeque;

/**
 * Detector de falhas: a partir de quando cada heartbeat de um par chegou, decide se ele parece morto.
 *
 * Numa rede assíncrona é impossível distinguir um nó morto de um nó lento (ou de uma rede lenta).
 * Todo detector é um palpite: mais agressivo detecta mais cedo e acusa mais nós vivos; mais
 * conservador acusa menos e demora mais.
 */
interface FailureDetector {

    /** Nível de suspeita agora: para o timeout, segundos sem notícia; para o phi, o próprio φ. */
    double level(ArrivalWindow w, long now);

    boolean suspect(ArrivalWindow w, long now);

    String name();

    // ---------------------------------------------------------------------------------------

    /** Janela com os intervalos entre heartbeats novos de um par, e quando chegou o último. */
    final class ArrivalWindow {
        static final int SIZE = 100;
        private final ArrayDeque<Long> intervals = new ArrayDeque<>();
        private long sum;
        private boolean first = true;
        long lastArrival;

        /** Começa com uma amostra artificial de {@code initialIntervalMs}: no início, com poucas amostras, um intervalo
         *  curto derrubaria a média e o φ dispararia. O Cassandra faz o mesmo (2 s), porque errar para cima é mais seguro. */
        ArrivalWindow(long now, long initialIntervalMs) {
            this.lastArrival = now;
            intervals.addLast(initialIntervalMs);
            sum = initialIntervalMs;
        }

        void arrived(long now) {
            if (first) {                  // o intervalo desde "conheci este par" não é um intervalo entre heartbeats
                first = false;
                lastArrival = now;
                return;
            }
            long gap = now - lastArrival;
            intervals.addLast(gap);
            sum += gap;
            if (intervals.size() > SIZE) sum -= intervals.removeFirst();
            lastArrival = now;
        }

        double mean() {
            return (double) sum / intervals.size();
        }

        long sinceLast(long now) {
            return now - lastArrival;
        }
    }

    // ---------------------------------------------------------------------------------------

    /** O jeito ingênuo: suspeito se passou mais de {@code timeoutMs} sem heartbeat novo. Igual para todo par. */
    record FixedTimeout(long timeoutMs) implements FailureDetector {
        public double level(ArrivalWindow w, long now) {
            return w.sinceLast(now) / 1000.0;
        }

        public boolean suspect(ArrivalWindow w, long now) {
            return w.sinceLast(now) > timeoutMs;
        }

        public String name() {
            return "timeout " + timeoutMs / 1000 + " s";
        }
    }

    /**
     * Phi accrual (Hayashibara et al., 2004), como no Cassandra.
     *
     * Em vez de sim/não, devolve um nível de suspeita contínuo:
     *   φ = −log₁₀ P(o próximo heartbeat demorar ainda mais do que já demorou)
     * Modelando os intervalos como exponenciais com a média observada para AQUELE par,
     * P = e^(−Δt/média), e φ = (Δt / média) · log₁₀ e ≈ 0,434 · Δt / média.
     *
     * φ = 1 quer dizer ~10% de chance de o heartbeat ainda chegar; φ = 8, ~1 em 100 milhões.
     * O limiar é uma probabilidade de erro, não um tempo. E o tempo equivalente se adapta: para um
     * par que costuma mandar heartbeat a cada 1 s, φ = 8 dá ~18 s; para um que manda a cada 3 s, ~55 s.
     * O Cassandra usa phi_convict_threshold = 8 por padrão.
     */
    record PhiAccrual(double threshold) implements FailureDetector {
        static final double LOG10_E = Math.log10(Math.E);

        public double level(ArrivalWindow w, long now) {
            return LOG10_E * w.sinceLast(now) / w.mean();
        }

        public boolean suspect(ArrivalWindow w, long now) {
            return level(w, now) > threshold;
        }

        public String name() {
            return "phi " + (threshold == Math.floor(threshold) ? String.valueOf((int) threshold) : String.valueOf(threshold));
        }
    }
}
