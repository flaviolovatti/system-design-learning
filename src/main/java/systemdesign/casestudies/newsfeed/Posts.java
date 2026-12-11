package systemdesign.casestudies.newsfeed;

import java.util.Arrays;
import java.util.List;

/**
 * Tabela de posts: o id cresce com o tempo (como um Snowflake), então "mais novo" = "id maior".
 * Para o pull, cada autor tem a lista dos próprios ids em ordem: buscar os mais novos antes de um cursor
 * é uma busca binária nessa lista (no banco real, um índice (autor, id)).
 *
 * As timelines guardam só ids; o conteúdo vem daqui na hora de mostrar (hidratação). Por isso apagar ou
 * editar um post não exige mexer nos milhões de timelines onde o id está: basta marcar aqui.
 */
final class Posts {

    private final int[][] byAuthor;
    private final int[] countByAuthor;
    private int[] author = new int[1 << 16];
    private boolean[] deleted = new boolean[1 << 16];
    private int next = 1;          // id 0 não é usado: 0 vale "sem limite inferior" nas timelines

    Posts(int users) {
        byAuthor = new int[users][];
        countByAuthor = new int[users];
    }

    int publish(int a) {
        int id = next++;
        if (id >= author.length) {
            author = Arrays.copyOf(author, author.length * 2);
            deleted = Arrays.copyOf(deleted, deleted.length * 2);
        }
        author[id] = a;
        int[] list = byAuthor[a];
        if (list == null) list = byAuthor[a] = new int[4];
        if (countByAuthor[a] == list.length) list = byAuthor[a] = Arrays.copyOf(list, list.length * 2);
        list[countByAuthor[a]++] = id;
        return id;
    }

    /** Acrescenta a {@code out} os até {@code limit} posts mais novos de {@code a} com id < cursor. */
    void latestOf(int a, int limit, int cursor, List<Integer> out) {
        int n = countByAuthor[a];
        if (n == 0) return;
        int[] list = byAuthor[a];
        int lo = 0, hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list[mid] < cursor) lo = mid + 1; else hi = mid;
        }
        for (int i = lo - 1, taken = 0; i >= 0 && taken < limit; i--, taken++) out.add(list[i]);
    }

    int authorOf(int id) {
        return author[id];
    }

    void delete(int id) {
        deleted[id] = true;
    }

    boolean isDeleted(int id) {
        return deleted[id];
    }

    int count() {
        return next - 1;
    }
}
