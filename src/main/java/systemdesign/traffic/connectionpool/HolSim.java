package systemdesign.traffic.connectionpool;

import java.util.Arrays;
import java.util.Random;

/**
 * Head-of-line blocking no carregamento de uma página: 20 respostas, uma delas lenta para gerar.
 *
 * Premissas: RTT de 40 ms; enlace de 1 pacote/ms (~11 Mbit/s) dividido igualmente entre o que está pronto;
 * respostas pequenas de 8 pacotes geradas em 5 ms; a resposta de índice 3 (a 4ª) leva 300 ms para ser gerada; um pacote
 * perdido chega 1 RTT depois (retransmissão rápida).
 *
 * Ordem de entrega: no TCP a aplicação só recebe um byte quando todos os anteriores da CONEXÃO chegaram;
 * no QUIC (HTTP/3), quando todos os anteriores do mesmo STREAM chegaram.
 */
final class HolSim {

    enum Mode { H1_ONE, H1_SIX, H1_PIPELINE, H2, H3 }

    static final int N = 20, PKTS = 8, SLOW = 3;
    static final double RTT = 40, SMALL_GEN = 5, SLOW_GEN = 300;

    /** Tempo em que cada resposta fica completa no cliente (ms). */
    static double[] run(Mode mode, double loss, Random rnd) {
        int conns = mode == Mode.H1_SIX ? 6 : 1;
        double[] done = new double[N];
        // estado por resposta
        double[] readyAt = new double[N];          // quando o servidor pode começar a mandar
        int[] sent = new int[N];
        double[] lastDeliv = new double[N];
        boolean[] started = new boolean[N];
        double[] connDeliv = new double[conns];    // entrega em ordem por conexão (TCP)
        int[] connOf = new int[N];
        Arrays.fill(readyAt, Double.POSITIVE_INFINITY);
        // quem começa
        if (mode == Mode.H1_ONE || mode == Mode.H1_SIX) {
            for (int i = 0; i < Math.min(conns, N); i++) { connOf[i] = i; issue(i, 0, readyAt, started); }
        } else {
            for (int i = 0; i < N; i++) { connOf[i] = 0; issue(i, 0, readyAt, started); }
        }
        int next = conns;                           // próxima requisição a mandar no HTTP/1.1
        int finished = 0;
        double t = 0;
        while (finished < N) {
            // quem pode mandar um pacote agora
            int pick = -1, ready = 0;
            for (int i = 0; i < N; i++) {
                if (!started[i] || sent[i] >= PKTS || readyAt[i] > t) continue;
                if (mode == Mode.H1_PIPELINE && i > 0 && sent[i - 1] < PKTS) continue;   // respostas em ordem
                ready++;
            }
            if (ready == 0) { t += 1; continue; }
            // um pacote por ms, rodízio entre os prontos (o enlace é dividido)
            int k = (int) (t % ready), seen = 0;
            for (int i = 0; i < N; i++) {
                if (!started[i] || sent[i] >= PKTS || readyAt[i] > t) continue;
                if (mode == Mode.H1_PIPELINE && i > 0 && sent[i - 1] < PKTS) continue;
                if (seen++ == k) { pick = i; break; }
            }
            double arrive = t + RTT / 2 + (rnd.nextDouble() < loss ? RTT : 0);
            double deliv;
            if (mode == Mode.H3) deliv = Math.max(arrive, lastDeliv[pick]);
            else { int c = connOf[pick]; deliv = Math.max(arrive, connDeliv[c]); connDeliv[c] = deliv; }
            lastDeliv[pick] = Math.max(lastDeliv[pick], deliv);
            sent[pick]++;
            if (sent[pick] == PKTS) {
                done[pick] = lastDeliv[pick];
                finished++;
                if ((mode == Mode.H1_ONE || mode == Mode.H1_SIX) && next < N) {
                    connOf[next] = connOf[pick];
                    issue(next, done[pick], readyAt, started);   // o pedido seguinte só sai quando a resposta chega
                    next++;
                }
            }
            t += 1;
        }
        return done;
    }

    private static void issue(int i, double at, double[] readyAt, boolean[] started) {
        started[i] = true;
        readyAt[i] = at + RTT / 2 + (i == SLOW ? SLOW_GEN : SMALL_GEN);
    }
}
