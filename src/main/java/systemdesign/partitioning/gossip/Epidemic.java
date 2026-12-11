package systemdesign.partitioning.gossip;

import java.util.Random;

/**
 * Modelo epidêmico em rodadas síncronas: quantas rodadas até TODOS os N nós saberem de um boato.
 *
 *  - PUSH: em cada rodada, cada nó que já sabe conta para {@code fanout} nós aleatórios.
 *    Começa rápido (dobra a cada rodada) e termina devagar: no fim, quase todo envio vai para quem
 *    já sabe. Para fanout 1, a teoria (Pittel, 1987) dá log₂N + ln N rodadas.
 *  - PUSH-PULL: além disso, cada nó que ainda não sabe pergunta a um nó aleatório. O fim acelera,
 *    porque os poucos que faltam saem procurando em vez de esperar serem sorteados.
 *
 * O número de rodadas cresce com log N: dobrar o cluster custa ~1 rodada a mais.
 */
final class Epidemic {

    record Result(double rounds, double messagesPerNode) {
    }

    private Epidemic() {
    }

    static Result spread(int n, int fanout, boolean pull, int trials, long seed) {
        Random rnd = new Random(seed);
        long totalRounds = 0, totalMessages = 0;
        for (int t = 0; t < trials; t++) {
            boolean[] knows = new boolean[n];
            knows[0] = true;
            int informed = 1, rounds = 0;
            long messages = 0;
            while (informed < n) {
                rounds++;
                boolean[] next = knows.clone();
                for (int i = 0; i < n; i++) {
                    if (knows[i]) {
                        for (int f = 0; f < fanout; f++) {
                            next[randomOther(rnd, n, i)] = true;
                            messages++;
                        }
                    } else if (pull) {
                        messages++;
                        if (knows[randomOther(rnd, n, i)]) next[i] = true;
                    }
                }
                knows = next;
                informed = 0;
                for (boolean b : knows) if (b) informed++;
            }
            totalRounds += rounds;
            totalMessages += messages;
        }
        return new Result((double) totalRounds / trials, (double) totalMessages / trials / n);
    }

    static double pittel(int n) {
        return Math.log(n) / Math.log(2) + Math.log(n);
    }

    private static int randomOther(Random rnd, int n, int self) {
        int j = rnd.nextInt(n - 1);
        return j >= self ? j + 1 : j;
    }
}
