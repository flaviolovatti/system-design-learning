package systemdesign.storage.vectorsearch;

/**
 * Heap binário de pares (distância, id), sem objetos por elemento.
 * {@code max = false}: o topo é o mais próximo (fila de candidatos).
 * {@code max = true}: o topo é o mais distante (lista dos melhores, para descartar o pior).
 */
final class Heap {

    private final boolean max;
    private float[] d = new float[64];
    private int[] id = new int[64];
    private int size;

    Heap(boolean max) {
        this.max = max;
    }

    int size() {
        return size;
    }

    float topDist() {
        return d[0];
    }

    int topId() {
        return id[0];
    }

    private boolean before(float a, float b) {
        return max ? a > b : a < b;
    }

    void push(float dist, int node) {
        if (size == d.length) {
            d = java.util.Arrays.copyOf(d, size * 2);
            id = java.util.Arrays.copyOf(id, size * 2);
        }
        int i = size++;
        while (i > 0) {
            int p = (i - 1) >>> 1;
            if (!before(dist, d[p])) break;
            d[i] = d[p];
            id[i] = id[p];
            i = p;
        }
        d[i] = dist;
        id[i] = node;
    }

    /** Remove o topo; quem quiser o par lê topDist/topId antes. */
    void pop() {
        float ld = d[--size];
        int li = id[size];
        int i = 0;
        while (true) {
            int c = 2 * i + 1;
            if (c >= size) break;
            if (c + 1 < size && before(d[c + 1], d[c])) c++;
            if (!before(d[c], ld)) break;
            d[i] = d[c];
            id[i] = id[c];
            i = c;
        }
        d[i] = ld;
        id[i] = li;
    }

    /** Ids em ordem crescente de distância (esvazia o heap). */
    int[] drainAscending() {
        int n = size;
        int[] out = new int[n];
        if (max) {
            for (int i = n - 1; i >= 0; i--) { out[i] = topId(); pop(); }
        } else {
            for (int i = 0; i < n; i++) { out[i] = topId(); pop(); }
        }
        return out;
    }
}
