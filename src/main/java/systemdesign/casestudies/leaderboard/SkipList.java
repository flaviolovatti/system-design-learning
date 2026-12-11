package systemdesign.casestudies.leaderboard;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Skip list com "span", como o zskiplist do Redis (a estrutura por trás do sorted set).
 *
 * Uma lista ordenada com atalhos: cada nó sobe ao nível seguinte com probabilidade P = 1/4. Para buscar,
 * anda-se pelo nível mais alto enquanto o próximo ainda vem antes da chave, e desce-se um nível. Em média,
 * O(log n) passos, sem rebalanceamento: a aleatoriedade faz o papel das rotações de uma árvore.
 *
 * O detalhe que faz dela um leaderboard: cada ponteiro guarda o SPAN, quantos nós ele pula. Somando os spans
 * no caminho de uma busca, sai a posição (rank) do nó, também em O(log n). E dá para ir direto ao nó de
 * posição k (o "página 3 do ranking") somando spans até chegar em k.
 *
 * Ordem: maior pontuação primeiro; empate, quem chegou ANTES à pontuação (menor time); depois o nome.
 */
final class SkipList {

    static final int MAX_LEVEL = 32;
    static final double P = 0.25;

    static final class Node {
        final String member;
        final long score;
        final long time;
        final Node[] next;
        final int[] span;

        Node(String member, long score, long time, int level) {
            this.member = member;
            this.score = score;
            this.time = time;
            this.next = new Node[level];
            this.span = new int[level];
        }
    }

    private final Node head = new Node(null, 0, 0, MAX_LEVEL);
    private final Random rnd;
    private int level = 1;
    private int length;
    /** Comparações de chave feitas até agora (para medir o custo das operações). */
    long comparisons;

    SkipList(long seed) {
        this.rnd = new Random(seed);
    }

    /** {@code x} vem antes da chave (score, time, member) na ordem do ranking? */
    private boolean before(Node x, long score, long time, String member) {
        comparisons++;
        if (x.score != score) return x.score > score;
        if (x.time != time) return x.time < time;
        return x.member.compareTo(member) < 0;
    }

    private int randomLevel() {
        int lv = 1;
        while (lv < MAX_LEVEL && rnd.nextDouble() < P) lv++;
        return lv;
    }

    Node insert(String member, long score, long time) {
        Node[] update = new Node[MAX_LEVEL];
        int[] rank = new int[MAX_LEVEL];
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            rank[i] = i == level - 1 ? 0 : rank[i + 1];
            while (x.next[i] != null && before(x.next[i], score, time, member)) {
                rank[i] += x.span[i];
                x = x.next[i];
            }
            update[i] = x;
        }
        int lv = randomLevel();
        if (lv > level) {
            for (int i = level; i < lv; i++) {
                rank[i] = 0;
                update[i] = head;
                update[i].span[i] = length;
            }
            level = lv;
        }
        Node n = new Node(member, score, time, lv);
        for (int i = 0; i < lv; i++) {
            n.next[i] = update[i].next[i];
            update[i].next[i] = n;
            n.span[i] = update[i].span[i] - (rank[0] - rank[i]);
            update[i].span[i] = (rank[0] - rank[i]) + 1;
        }
        for (int i = lv; i < level; i++) update[i].span[i]++;
        length++;
        return n;
    }

    boolean delete(String member, long score, long time) {
        Node[] update = new Node[MAX_LEVEL];
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.next[i] != null && before(x.next[i], score, time, member)) x = x.next[i];
            update[i] = x;
        }
        x = x.next[0];
        if (x == null || !x.member.equals(member) || x.score != score || x.time != time) return false;
        for (int i = 0; i < level; i++) {
            if (update[i].next[i] == x) {
                update[i].span[i] += x.span[i] - 1;
                update[i].next[i] = x.next[i];
            } else {
                update[i].span[i]--;
            }
        }
        while (level > 1 && head.next[level - 1] == null) level--;
        length--;
        return true;
    }

    /** Posição (1 = primeiro) somando os spans do caminho até o nó. */
    int rank(String member, long score, long time) {
        int r = 0;
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.next[i] != null && (before(x.next[i], score, time, member) || x.next[i].member.equals(member))) {
                r += x.span[i];
                x = x.next[i];
                if (x.member.equals(member)) return r;
            }
        }
        return 0;
    }

    /** O nó na posição {@code rank} (1 = primeiro), descendo pelos spans. */
    Node byRank(int rank) {
        int traversed = 0;
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.next[i] != null && traversed + x.span[i] <= rank) {
                comparisons++;
                traversed += x.span[i];
                x = x.next[i];
            }
            if (traversed == rank) return x;
        }
        return null;
    }

    /** {@code count} nós a partir da posição {@code start} (1 = primeiro). */
    List<Node> range(int start, int count) {
        List<Node> out = new ArrayList<>();
        Node x = byRank(start);
        while (x != null && out.size() < count) {
            out.add(x);
            x = x.next[0];
        }
        return out;
    }

    /** Quantos têm pontuação estritamente maior que {@code score} (para juntar ranks de vários shards). */
    int countAbove(long score) {
        int r = 0;
        Node x = head;
        for (int i = level - 1; i >= 0; i--) {
            while (x.next[i] != null) {
                comparisons++;
                if (x.next[i].score <= score) break;
                r += x.span[i];
                x = x.next[i];
            }
        }
        return r;
    }

    int size() {
        return length;
    }

    int levels() {
        return level;
    }

    /** Quantos nós têm exatamente cada altura (índice 1 = altura 1). */
    long[] heightHistogram() {
        long[] h = new long[MAX_LEVEL + 1];
        for (Node x = head.next[0]; x != null; x = x.next[0]) h[x.next.length]++;
        return h;
    }
}
