package systemdesign.storage.vectorsearch;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * IVF (inverted file): k-means divide o espaço em {@code nlist} células; cada vetor vai para a lista
 * do centróide mais próximo. A consulta compara com os centróides, abre só as {@code nprobe} listas
 * mais próximas e faz força bruta dentro delas.
 *
 * Erro típico: o vizinho verdadeiro está numa célula vizinha que não foi aberta (a consulta cai
 * perto da borda). Mais nprobe = mais recall e mais comparações.
 */
final class Ivf {

    float[][] centroids;
    int[][] lists;
    long comparisons;

    void train(float[][] data, int nlist, int iters, int sample, long seed) {
        Random rnd = new Random(seed);
        int dim = data[0].length;
        float[][] s = new float[Math.min(sample, data.length)][];
        for (int i = 0; i < s.length; i++) s[i] = data[rnd.nextInt(data.length)];
        centroids = new float[nlist][];
        for (int c = 0; c < nlist; c++) centroids[c] = s[rnd.nextInt(s.length)].clone();
        for (int it = 0; it < iters; it++) {
            float[][] sum = new float[nlist][dim];
            int[] cnt = new int[nlist];
            for (float[] v : s) {
                int c = nearest(v);
                cnt[c]++;
                for (int j = 0; j < dim; j++) sum[c][j] += v[j];
            }
            for (int c = 0; c < nlist; c++) {
                if (cnt[c] == 0) { centroids[c] = s[rnd.nextInt(s.length)].clone(); continue; }
                for (int j = 0; j < dim; j++) sum[c][j] /= cnt[c];
                centroids[c] = sum[c];
            }
        }
        List<List<Integer>> tmp = new ArrayList<>();
        for (int c = 0; c < nlist; c++) tmp.add(new ArrayList<>());
        for (int i = 0; i < data.length; i++) tmp.get(nearest(data[i])).add(i);
        lists = new int[nlist][];
        for (int c = 0; c < nlist; c++) lists[c] = tmp.get(c).stream().mapToInt(Integer::intValue).toArray();
    }

    private int nearest(float[] v) {
        int best = 0;
        float bd = Float.MAX_VALUE;
        for (int c = 0; c < centroids.length; c++) {
            float d = Vectors.l2(v, centroids[c]);
            if (d < bd) { bd = d; best = c; }
        }
        return best;
    }

    int[] search(float[][] data, float[] q, int k, int nprobe) {
        Heap cells = new Heap(true);
        for (int c = 0; c < centroids.length; c++) {
            comparisons++;
            float d = Vectors.l2(q, centroids[c]);
            if (cells.size() < nprobe) cells.push(d, c);
            else if (d < cells.topDist()) { cells.pop(); cells.push(d, c); }
        }
        Heap best = new Heap(true);
        while (cells.size() > 0) {
            int c = cells.topId();
            cells.pop();
            for (int i : lists[c]) {
                comparisons++;
                float d = Vectors.l2(q, data[i]);
                if (best.size() < k) best.push(d, i);
                else if (d < best.topDist()) { best.pop(); best.push(d, i); }
            }
        }
        return best.drainAscending();
    }
}
