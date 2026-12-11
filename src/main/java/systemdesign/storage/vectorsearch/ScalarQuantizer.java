package systemdesign.storage.vectorsearch;

/**
 * Quantização escalar int8: cada coordenada vira 1 byte em vez de 4.
 * Por dimensão, guarda o mínimo e o passo ((máx − mín)/255); o código é round((x − mín)/passo).
 * A consulta continua em float e é comparada com o vetor reconstruído (distância assimétrica).
 *
 * 4× menos memória, ao custo de um erro pequeno em cada distância, que basta para trocar a ordem
 * de vizinhos quase empatados. A correção usual: buscar mais candidatos com os códigos e
 * reordenar os melhores com os vetores completos (rerank).
 */
final class ScalarQuantizer {

    private final float[] min;
    private final float[] step;
    final byte[][] codes;
    long comparisons;

    ScalarQuantizer(float[][] data) {
        int dim = data[0].length;
        min = new float[dim];
        step = new float[dim];
        for (int j = 0; j < dim; j++) {
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (float[] v : data) { lo = Math.min(lo, v[j]); hi = Math.max(hi, v[j]); }
            min[j] = lo;
            step[j] = (hi - lo) / 255f;
        }
        codes = new byte[data.length][dim];
        for (int i = 0; i < data.length; i++) {
            for (int j = 0; j < dim; j++) {
                int c = Math.round((data[i][j] - min[j]) / step[j]);
                codes[i][j] = (byte) (Math.max(0, Math.min(255, c)) - 128);
            }
        }
    }

    float dist(float[] q, int i) {
        comparisons++;
        byte[] c = codes[i];
        float s = 0;
        for (int j = 0; j < q.length; j++) {
            float x = min[j] + (c[j] + 128) * step[j];
            float d = q[j] - x;
            s += d * d;
        }
        return s;
    }

    /** Força bruta sobre os códigos; com {@code rerank > k}, reordena os rerank melhores com os floats. */
    int[] search(float[][] data, float[] q, int k, int rerank) {
        int keep = Math.max(k, rerank);
        Heap best = new Heap(true);
        for (int i = 0; i < codes.length; i++) {
            float d = dist(q, i);
            if (best.size() < keep) best.push(d, i);
            else if (d < best.topDist()) { best.pop(); best.push(d, i); }
        }
        int[] cand = best.drainAscending();
        if (rerank <= k) return java.util.Arrays.copyOf(cand, k);
        Heap fin = new Heap(true);
        for (int i : cand) {
            float d = Vectors.l2(q, data[i]);
            if (fin.size() < k) fin.push(d, i);
            else if (d < fin.topDist()) { fin.pop(); fin.push(d, i); }
        }
        return fin.drainAscending();
    }

    long bytes() {
        return (long) codes.length * codes[0].length + 8L * min.length;
    }
}
