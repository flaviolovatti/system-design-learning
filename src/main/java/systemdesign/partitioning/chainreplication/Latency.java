package systemdesign.partitioning.chainreplication;

import java.util.Arrays;

/**
 * Latência de escrita por desenho de replicação, sorteando a latência de cada mensagem.
 *
 * <p>Premissa de cada salto: 0,5 ms fixos + exponencial de média 0,2 ms + 1% de chance de um
 * soluço de 10 ms (pausa de GC, retransmissão). Todos os desenhos usam o mesmo sorteio.
 */
final class Latency {

    static double hop(Rng r) {
        return 0.5 + r.exp(0.2) + (r.nextDouble() < 0.01 ? 10.0 : 0.0);
    }

    /** Cadeia com n nós: cliente → head → … → tail → cliente, tudo em série. */
    static double chain(Rng r, int n) {
        double t = hop(r);
        for (int i = 1; i < n; i++) t += hop(r);
        return t + hop(r);
    }

    /** Primário + (n − 1) backups em paralelo; espera todos. */
    static double primaryBackup(Rng r, int n) {
        double worst = 0;
        for (int i = 1; i < n; i++) worst = Math.max(worst, hop(r) + hop(r));
        return hop(r) + worst + hop(r);
    }

    /** Líder + 2f seguidores (Raft/Paxos); espera f acks: maioria contando o líder. */
    static double quorum(Rng r, int f) {
        double[] rtt = new double[2 * f];
        for (int i = 0; i < rtt.length; i++) rtt[i] = hop(r) + hop(r);
        Arrays.sort(rtt);
        return hop(r) + rtt[f - 1] + hop(r);
    }

    interface Design {
        double sample(Rng r);
    }

    /** p50, p99 e p99,9 em ms. */
    static double[] percentiles(Design d, int samples, long seed) {
        Rng r = new Rng(seed);
        double[] x = new double[samples];
        for (int i = 0; i < samples; i++) x[i] = d.sample(r);
        Arrays.sort(x);
        return new double[] {x[samples / 2], x[(int) (samples * 0.99)], x[(int) (samples * 0.999)]};
    }
}
