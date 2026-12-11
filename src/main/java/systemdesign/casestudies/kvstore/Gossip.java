package systemdesign.casestudies.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Membership por gossip (exemplo 19), simplificado: a cada segundo cada nó vivo incrementa o próprio
 * heartbeat e troca a tabela inteira com um par aleatório (push-pull, fica o maior). Um observador
 * considera um nó morto quando o heartbeat dele não sobe por {@code timeout} segundos.
 */
final class Gossip {

    record Result(int secondsUntilAllKnow, int secondsUntilFirstKnows) {
    }

    private Gossip() {
    }

    /** Segundos até todos os vivos saberem que {@code dead} caiu (detecção por timeout). */
    static Result detectCrash(int nodes, int timeout, long seed) {
        Random rnd = new Random(seed);
        long[][] hb = new long[nodes][nodes];        // hb[observador][nó]
        int[][] lastChange = new int[nodes][nodes];
        boolean[] alive = new boolean[nodes];
        java.util.Arrays.fill(alive, true);
        int dead = 0, crashAt = 30, first = -1;
        for (int t = 1; t < 600; t++) {
            if (t == crashAt) alive[dead] = false;
            for (int i = 0; i < nodes; i++) if (alive[i]) { hb[i][i]++; lastChange[i][i] = t; }
            for (int i = 0; i < nodes; i++) {
                if (!alive[i]) continue;
                int j;
                do { j = rnd.nextInt(nodes); } while (j == i);
                if (!alive[j]) continue;                  // mensagem para um morto se perde
                for (int k = 0; k < nodes; k++) {
                    long m = Math.max(hb[i][k], hb[j][k]);
                    if (m > hb[i][k]) { hb[i][k] = m; lastChange[i][k] = t; }
                    if (m > hb[j][k]) { hb[j][k] = m; lastChange[j][k] = t; }
                }
            }
            if (t <= crashAt) continue;
            int knowing = 0, living = 0;
            for (int i = 0; i < nodes; i++) {
                if (!alive[i]) continue;
                living++;
                if (t - lastChange[i][dead] > timeout) knowing++;
            }
            if (knowing > 0 && first < 0) first = t - crashAt;
            if (knowing == living) return new Result(t - crashAt, first);
        }
        return new Result(-1, first);
    }

    /** Segundos até todos conhecerem um nó novo que só conhece um seed. */
    static int join(int nodes, long seed) {
        Random rnd = new Random(seed);
        boolean[] knows = new boolean[nodes + 1];
        knows[nodes] = true;                          // o próprio nó novo
        knows[0] = true;                              // o seed fica sabendo na primeira conversa
        List<Integer> all = new ArrayList<>();
        for (int i = 0; i <= nodes; i++) all.add(i);
        for (int t = 1; t < 600; t++) {
            boolean[] next = knows.clone();
            for (int i : all) {
                int j;
                do { j = rnd.nextInt(nodes + 1); } while (j == i);
                if (knows[i] || knows[j]) { next[i] = true; next[j] = true; }
            }
            knows = next;
            boolean allK = true;
            for (boolean k : knows) allK &= k;
            if (allK) return t;
        }
        return -1;
    }
}
