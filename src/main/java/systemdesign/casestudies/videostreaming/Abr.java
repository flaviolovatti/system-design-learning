package systemdesign.casestudies.videostreaming;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;

/**
 * Player de vídeo com bitrate adaptativo (ABR), simulado segundo a segundo de rede.
 *
 * O vídeo é dividido em segmentos de {@code segmentSec} segundos, cada um disponível em várias
 * qualidades (a "escada de bitrates"). O player baixa um segmento por vez e escolhe a qualidade
 * do próximo. Enquanto baixa, o buffer esvazia; se zerar, o vídeo trava (rebuffering).
 *
 * Premissas declaradas: RTT de 50 ms por requisição, buffer máximo de 30 s, a reprodução começa
 * quando há 1 segmento no buffer, a banda da rede muda segundo a segundo (cadeia de Markov com
 * quedas ocasionais, como túneis ou Wi-Fi cheio).
 */
final class Abr {

    /** Escada de bitrates (kbps): 240p, 360p, 480p, 720p, 1080p. */
    static final int[] LADDER = {400, 800, 1400, 2800, 5000};
    static final String[] NAMES = {"240p", "360p", "480p", "720p", "1080p"};
    static final double RTT = 0.05, MAX_BUFFER = 30;

    /** Banda disponível (kbps) em cada segundo da sessão. */
    static double[] trace(long seed, int seconds) {
        Random r = new Random(seed);
        double[] levels = {600, 1200, 2500, 4000, 6000, 9000};
        int s = 2 + r.nextInt(3);
        double[] bw = new double[seconds];
        int drop = 0;
        for (int t = 0; t < seconds; t++) {
            if (drop > 0) {
                drop--;
                bw[t] = 250 * (0.8 + 0.4 * r.nextDouble());
                continue;
            }
            double p = r.nextDouble();
            if (p < 0.006) drop = 5 + r.nextInt(16);               // túnel: 5 a 20 s quase sem rede
            else if (p < 0.04 && s > 0) s--;
            else if (p < 0.08 && s < levels.length - 1) s++;
            bw[t] = levels[s] * (0.8 + 0.4 * r.nextDouble());
        }
        return bw;
    }

    interface Policy {
        int choose(Player p);
        String name();
    }

    record Fixed(int q) implements Policy {
        public int choose(Player p) { return q; }
        public String name() { return "fixo " + NAMES[q]; }
    }

    /** Pela vazão: média harmônica dos últimos 5 downloads, com margem de 20%. */
    record Throughput() implements Policy {
        public int choose(Player p) {
            if (p.history.isEmpty()) return 0;
            double inv = 0;
            for (double x : p.history) inv += 1 / x;
            double est = p.history.size() / inv * 0.8;
            return highestBelow(est);
        }
        public String name() { return "pela vazão"; }
    }

    /** Pelo buffer (estilo BBA): abaixo de 5 s, a menor; acima de 25 s, a maior; no meio, linear. */
    record Buffer() implements Policy {
        public int choose(Player p) {
            double b = p.buffer;
            if (b < 5) return 0;
            if (b > 25) return LADDER.length - 1;
            double rate = LADDER[0] + (b - 5) / 20 * (LADDER[LADDER.length - 1] - LADDER[0]);
            return highestBelow(rate);
        }
        public String name() { return "pelo buffer"; }
    }

    /** Híbrido: pela vazão, mas com o buffer abaixo de 10 s fica com a menor das duas escolhas. */
    record Hybrid() implements Policy {
        public int choose(Player p) {
            int byThroughput = new Throughput().choose(p);
            if (p.buffer >= 10) return byThroughput;
            return Math.min(byThroughput, new Buffer().choose(p));
        }
        public String name() { return "híbrido"; }
    }

    static int highestBelow(double kbps) {
        int q = 0;
        for (int i = 0; i < LADDER.length; i++) if (LADDER[i] <= kbps) q = i;
        return q;
    }

    /** Estado e métricas de uma sessão. */
    static final class Player {
        final Deque<Double> history = new ArrayDeque<>();
        double buffer, t, startup = -1, stall;
        int stalls, switches, last = -1;
        double bitrateSum;
        int segments;
        int[] perQuality = new int[LADDER.length];
        /** Instante (s) em que cada segmento foi pedido, e a qualidade. Para o gráfico e a reação a quedas. */
        final java.util.List<double[]> log = new java.util.ArrayList<>();
    }

    /**
     * Roda uma sessão: {@code videoSec} de vídeo em segmentos de {@code segmentSec}, sobre a banda {@code bw}.
     */
    static Player run(Policy policy, double[] bw, int videoSec, double segmentSec) {
        Player p = new Player();
        int n = (int) Math.ceil(videoSec / segmentSec);
        boolean playing = false;
        boolean stalled = false;
        for (int i = 0; i < n; i++) {
            int q = policy.choose(p);
            if (p.last >= 0 && q != p.last) p.switches++;
            p.last = q;
            p.log.add(new double[]{p.t, q});
            double bits = LADDER[q] * segmentSec;             // kbit
            double start = p.t;
            double dt = RTT;
            advance(p, dt, playing);
            if (playing && p.buffer <= 0 && !stalled) { stalled = true; p.stalls++; }
            while (bits > 0) {
                int sec = (int) Math.min(bw.length - 1, p.t);
                double rate = bw[sec];
                double step = Math.min(0.1, bits / rate);
                bits = step < 0.1 ? 0 : bits - rate * step;   // o último pedaço termina exato (evita resto de ponto flutuante)
                double before = p.buffer;
                advance(p, step, playing);
                if (playing && p.buffer <= 0) {
                    p.stall += step - Math.max(0, before);
                    if (!stalled) { stalled = true; p.stalls++; }
                }
            }
            double took = p.t - start;
            p.history.addLast(LADDER[q] * segmentSec / took);
            if (p.history.size() > 5) p.history.removeFirst();
            p.buffer = Math.max(0, p.buffer) + segmentSec;
            stalled = false;
            p.bitrateSum += LADDER[q];
            p.segments++;
            p.perQuality[q]++;
            if (!playing) { playing = true; p.startup = p.t; }
            if (p.buffer > MAX_BUFFER) advance(p, p.buffer - MAX_BUFFER, true);   // buffer cheio: espera
        }
        return p;
    }

    private static void advance(Player p, double dt, boolean playing) {
        p.t += dt;
        if (playing) p.buffer -= dt;
    }
}
