package systemdesign.casestudies.leaderboard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;

/**
 * Duas alternativas para comparar com a skip list.
 */
final class Baselines {

    private Baselines() {
    }

    /**
     * O jeito ingênuo, equivalente a uma tabela sem índice em pontuação:
     *   rank:  SELECT COUNT(*) FROM jogadores WHERE pontos &gt; :meus   → varre todo mundo, O(n)
     *   top-N: SELECT ... ORDER BY pontos DESC LIMIT N              → varre todo mundo com um heap de N, O(n log N)
     * A escrita é barata (O(1)); toda leitura de ranking custa a tabela inteira.
     */
    static final class Naive {
        private final Map<String, long[]> scores = new HashMap<>();   // membro → {score, time}
        long comparisons;

        void zadd(String member, long score, long time) {
            scores.put(member, new long[]{score, time});
        }

        int rank(String member) {
            long[] me = scores.get(member);
            int better = 0;
            for (Map.Entry<String, long[]> e : scores.entrySet()) {
                comparisons++;
                long[] o = e.getValue();
                if (o[0] > me[0] || (o[0] == me[0] && (o[1] < me[1] || (o[1] == me[1] && e.getKey().compareTo(member) < 0)))) better++;
            }
            return better + 1;
        }

        List<String> top(int n) {
            Comparator<Map.Entry<String, long[]>> worstFirst = Comparator.<Map.Entry<String, long[]>>comparingLong(e -> e.getValue()[0])
                    .thenComparing(e -> -e.getValue()[1]);
            PriorityQueue<Map.Entry<String, long[]>> heap = new PriorityQueue<>(worstFirst);
            for (Map.Entry<String, long[]> e : scores.entrySet()) {
                comparisons++;
                heap.add(e);
                if (heap.size() > n) heap.poll();
            }
            List<String> out = new ArrayList<>();
            while (!heap.isEmpty()) out.add(0, heap.poll().getKey());
            return out;
        }
    }

    /**
     * Índice ordenado SEM contagem por subárvore: um TreeMap (árvore rubro-negra), ou um índice B-tree comum.
     * Top-N é rápido (anda N passos a partir do início). Mas "qual a minha posição?" exige contar quantos vêm
     * antes, e a árvore não sabe: headMap(k).size() percorre todos eles. É o OFFSET lento do SQL.
     */
    static final class OrderedIndex {
        record Key(long score, long time, String member) {
        }

        long comparisons;
        private final Comparator<Key> base = Comparator.comparingLong((Key k) -> -k.score())
                .thenComparingLong(Key::time).thenComparing(Key::member);
        private final Comparator<Key> ORDER = (x, y) -> { comparisons++; return base.compare(x, y); };
        private final TreeMap<Key, Boolean> tree = new TreeMap<>(ORDER);
        private final Map<String, Key> dict = new HashMap<>();

        void zadd(String member, long score, long time) {
            Key old = dict.get(member);
            if (old != null) tree.remove(old);
            Key k = new Key(score, time, member);
            tree.put(k, Boolean.TRUE);
            dict.put(member, k);
        }

        int rank(String member) {
            return tree.headMap(dict.get(member)).size() + 1;      // size() de uma view percorre os elementos
        }

        List<String> top(int n) {
            List<String> out = new ArrayList<>();
            for (Key k : tree.keySet()) {
                if (out.size() == n) break;
                out.add(k.member());
            }
            return out;
        }
    }
}
