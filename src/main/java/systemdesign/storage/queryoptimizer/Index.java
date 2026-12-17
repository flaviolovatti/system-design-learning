package systemdesign.storage.queryoptimizer;

import java.util.Arrays;

/**
 * Índice secundário como a folha de uma B+tree: entradas (chave, linha) ordenadas, 300 por página.
 * Chaves repetidas ficam em ordem de linha, como no B-tree do Postgres 12+ (desempate pelo TID).
 * As páginas internas são consideradas em cache; só folhas e heap custam leitura.
 */
final class Index {
    static final int PER_LEAF = 300;
    final String name;
    final long[] e;
    final int rowsPerPage;

    Index(String name, int[] col, int rows, int rowsPerPage) {
        this.name = name;
        this.rowsPerPage = rowsPerPage;
        e = new long[rows];
        for (int i = 0; i < rows; i++) e[i] = ((long) col[i] << 32) | i;
        Arrays.sort(e);
    }

    int size() {
        return e.length;
    }

    int leafPages() {
        return (e.length + PER_LEAF - 1) / PER_LEAF;
    }

    int key(int i) {
        return (int) (e[i] >>> 32);
    }

    int row(int i) {
        return (int) e[i];
    }

    /** Primeira posição com chave maior ou igual a key. */
    int lower(int key) {
        long t = (long) key << 32;
        int lo = 0, hi = e.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (e[mid] < t) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
