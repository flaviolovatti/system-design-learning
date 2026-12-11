package systemdesign.storage.vectorsearch;

import java.util.function.IntPredicate;

/**
 * Busca exata: compara a consulta com TODOS os vetores. É a verdade usada para medir o recall
 * dos índices aproximados, e o custo cresce linearmente com N.
 */
final class BruteForce {

    long comparisons;

    int[] search(float[][] data, float[] q, int k, IntPredicate accept) {
        Heap best = new Heap(true);
        for (int i = 0; i < data.length; i++) {
            if (accept != null && !accept.test(i)) continue;
            comparisons++;
            float dist = Vectors.l2(q, data[i]);
            if (best.size() < k) best.push(dist, i);
            else if (dist < best.topDist()) { best.pop(); best.push(dist, i); }
        }
        return best.drainAscending();
    }
}
