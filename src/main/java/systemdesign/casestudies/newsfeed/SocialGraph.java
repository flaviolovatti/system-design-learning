package systemdesign.casestudies.newsfeed;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/**
 * Rede social sintética com distribuição de cauda longa, como as reais: a maioria das contas tem poucos
 * seguidores e umas poucas têm uma fração enorme da rede.
 *
 * Cada usuário segue entre 10 e ~300 contas. Parte das escolhas é por popularidade (peso ∝ 1/posição^α,
 * a "lei de potência": quem já é famoso atrai mais) e parte é uniforme (amigos e conhecidos).
 * O resultado guarda as duas direções: quem eu sigo (para ler o feed) e quem me segue (para o fan-out).
 */
final class SocialGraph {

    final int users;
    final int[][] followees;   // quem cada usuário segue
    final int[][] followers;   // quem segue cada usuário

    private SocialGraph(int users, int[][] followees, int[][] followers) {
        this.users = users;
        this.followees = followees;
        this.followers = followers;
    }

    static SocialGraph generate(int n, double alpha, double popularShare, long seed) {
        Random rnd = new Random(seed);
        // posição de popularidade aleatória: o usuário 0 não é necessariamente o mais famoso
        int[] rankOf = new int[n];
        for (int i = 0; i < n; i++) rankOf[i] = i;
        for (int i = n - 1; i > 0; i--) {
            int j = rnd.nextInt(i + 1);
            int t = rankOf[i]; rankOf[i] = rankOf[j]; rankOf[j] = t;
        }
        int[] userAtRank = new int[n];
        for (int u = 0; u < n; u++) userAtRank[rankOf[u]] = u;
        double[] cumulative = new double[n];
        double sum = 0;
        for (int r = 0; r < n; r++) {
            sum += 1.0 / Math.pow(r + 1, alpha);
            cumulative[r] = sum;
        }

        int[][] followees = new int[n][];
        int[] followerCount = new int[n];
        for (int u = 0; u < n; u++) {
            int k = (int) Math.min(300, Math.round(10 * Math.exp(rnd.nextGaussian() * 0.8 + 1.2)));
            k = Math.max(10, Math.min(k, n - 1));
            Set<Integer> chosen = new HashSet<>();
            while (chosen.size() < k) {
                int v;
                if (rnd.nextDouble() < popularShare) {
                    double x = rnd.nextDouble() * sum;
                    int r = Arrays.binarySearch(cumulative, x);
                    if (r < 0) r = -r - 1;
                    v = userAtRank[Math.min(r, n - 1)];
                } else {
                    v = rnd.nextInt(n);
                }
                if (v != u) chosen.add(v);
            }
            followees[u] = chosen.stream().mapToInt(Integer::intValue).toArray();
            for (int v : followees[u]) followerCount[v]++;
        }
        int[][] followers = new int[n][];
        int[] fill = new int[n];
        for (int v = 0; v < n; v++) followers[v] = new int[followerCount[v]];
        for (int u = 0; u < n; u++) for (int v : followees[u]) followers[v][fill[v]++] = u;
        return new SocialGraph(n, followees, followers);
    }

    long edges() {
        long e = 0;
        for (int[] f : followees) e += f.length;
        return e;
    }

    /** Contagens de seguidores, em ordem crescente. */
    int[] sortedFollowerCounts() {
        int[] c = new int[users];
        for (int i = 0; i < users; i++) c[i] = followers[i].length;
        Arrays.sort(c);
        return c;
    }
}
