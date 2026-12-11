package systemdesign.storage.sketches;

/**
 * Count-Min Sketch (Cormode e Muthukrishnan, 2005): estima QUANTAS VEZES cada elemento apareceu.
 *
 * Uma tabela de d linhas × w colunas de contadores, todos 0, e uma função de hash por linha.
 *  - add(x): em cada linha i, soma 1 no contador da coluna h_i(x).
 *  - estimate(x): o MÍNIMO dos d contadores de x.
 * Cada contador soma x e os outros elementos que caíram na mesma coluna (colisões). Por isso a
 * estimativa nunca é menor que o valor real: só SUPERESTIMA. E o mínimo entre d linhas pega a linha
 * com menos colisões.
 *
 * Garantia: com w = ⌈e/ε⌉ e d = ⌈ln(1/δ)⌉, a estimativa passa do real por no máximo ε·N (N = total de
 * eventos) com probabilidade 1 − δ. O tamanho depende de ε e δ, não de quantos elementos distintos há.
 *
 * Conservative update: em vez de somar em todas as linhas, só sobe os contadores que estão no mínimo
 * (os outros já estão superestimados). Reduz bastante o erro, mas impede subtrações.
 */
public class CountMinSketch {

    private final int depth;
    private final int width;
    private final long[][] table;
    private final boolean conservative;
    private final int[] scratch;
    private long total;

    public CountMinSketch(int depth, int width, boolean conservative) {
        this.depth = depth;
        this.width = width;
        this.table = new long[depth][width];
        this.conservative = conservative;
        this.scratch = new int[depth];
    }

    public static CountMinSketch forError(double epsilon, double delta, boolean conservative) {
        int w = (int) Math.ceil(Math.E / epsilon);
        int d = (int) Math.ceil(Math.log(1 / delta));
        return new CountMinSketch(d, w, conservative);
    }

    /** A coluna de x em cada linha, com double hashing (h1 + i·h2), como no Bloom filter. */
    int[] columns(String key) {
        long h1 = Hash64.hash(key, Hash64.SEED_1);
        long h2 = Hash64.hash(key, Hash64.SEED_2) | 1;
        int[] out = new int[depth];
        for (int i = 0; i < depth; i++) out[i] = (int) Math.floorMod(h1 + i * h2, width);
        return out;
    }

    public void add(String key, long count) {
        total += count;
        int[] cols = columns(key);
        if (!conservative) {
            for (int i = 0; i < depth; i++) table[i][cols[i]] += count;
            return;
        }
        long min = Long.MAX_VALUE;
        for (int i = 0; i < depth; i++) min = Math.min(min, table[i][cols[i]]);
        long target = min + count;
        for (int i = 0; i < depth; i++) if (table[i][cols[i]] < target) table[i][cols[i]] = target;
    }

    public long estimate(String key) {
        int[] cols = columns(key);
        long min = Long.MAX_VALUE;
        for (int i = 0; i < depth; i++) min = Math.min(min, table[i][cols[i]]);
        return min;
    }

    long cell(int row, int col) {
        return table[row][col];
    }

    public int depth() {
        return depth;
    }

    public int width() {
        return width;
    }

    public long total() {
        return total;
    }

    /** ε correspondente a esta largura: o erro garantido é ε·N. */
    public double epsilon() {
        return Math.E / width;
    }

    public long sizeInBytes() {
        return (long) depth * width * 4;   // contadores de 32 bits, como no RedisBloom
    }
}
