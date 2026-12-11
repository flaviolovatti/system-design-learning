package systemdesign.storage.vectorsearch;

import java.util.Random;

/**
 * Vetores sintéticos e a distância usada em todo o exemplo.
 *
 * Embeddings de verdade saem de um modelo (texto, imagem) e se agrupam por assunto. Aqui os vetores
 * imitam isso: {@code clusters} centros aleatórios e pontos espalhados em volta de cada um, todos
 * normalizados (comprimento 1). Com vetores normalizados, a distância euclidiana ao quadrado é
 * 2 − 2·cos, então ordenar por L2 ou por similaridade de cosseno dá a mesma ordem.
 */
final class Vectors {

    private Vectors() {
    }

    /** n + extra vetores do mesmo processo: os n primeiros são a base, os outros servem de consultas. */
    static float[][] clustered(int n, int dim, int clusters, double spread, long seed) {
        Random rnd = new Random(seed);
        float[][] centers = new float[clusters][dim];
        for (float[] c : centers) for (int j = 0; j < dim; j++) c[j] = (float) rnd.nextGaussian();
        float[][] out = new float[n][dim];
        for (int i = 0; i < n; i++) {
            float[] c = centers[rnd.nextInt(clusters)];
            for (int j = 0; j < dim; j++) out[i][j] = c[j] + (float) (rnd.nextGaussian() * spread);
            normalize(out[i]);
        }
        return out;
    }

    static float[][] uniform(int n, int dim, Random rnd) {
        float[][] out = new float[n][dim];
        for (float[] v : out) for (int j = 0; j < dim; j++) v[j] = rnd.nextFloat();
        return out;
    }

    static void normalize(float[] v) {
        double s = 0;
        for (float x : v) s += x * x;
        float inv = (float) (1 / Math.sqrt(s));
        for (int j = 0; j < v.length; j++) v[j] *= inv;
    }

    /** Distância euclidiana ao quadrado (não precisa da raiz para ordenar). */
    static float l2(float[] a, float[] b) {
        float s = 0;
        for (int j = 0; j < a.length; j++) {
            float d = a[j] - b[j];
            s += d * d;
        }
        return s;
    }

    /** Fração dos k vizinhos verdadeiros que a busca devolveu. */
    static double recall(int[] got, int[] truth) {
        int hit = 0;
        for (int g : got) for (int t : truth) if (g == t) { hit++; break; }
        return (double) hit / truth.length;
    }
}
