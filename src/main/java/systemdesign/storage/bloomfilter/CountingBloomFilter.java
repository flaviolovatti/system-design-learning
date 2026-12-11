package systemdesign.storage.bloomfilter;

/**
 * Counting Bloom filter: troca cada bit por um contador pequeno, para permitir remoção.
 *
 *  - add(x): incrementa os k contadores.
 *  - remove(x): decrementa os k contadores.
 *  - mightContain(x): todos os k contadores > 0.
 *
 * Custos e riscos:
 *  - Memória: 4 bits por posição em vez de 1 (4x maior). 4 bits bastam na prática: com o filtro
 *    bem dimensionado, um contador passar de 15 é raríssimo. Aqui o contador satura em 15 e,
 *    saturado, nunca mais é decrementado (melhor um falso positivo eterno que um falso negativo).
 *  - Remover algo que NUNCA foi adicionado (mas deu falso positivo) decrementa contadores de
 *    outros elementos e cria falsos negativos. Só remova o que você sabe que adicionou.
 *
 * Para simplificar, um contador por byte; uma implementação real empacota dois por byte.
 */
public class CountingBloomFilter {

    static final int MAX = 15;

    private final byte[] counters;
    private final int m;
    private final int[] scratch;

    public CountingBloomFilter(int positions, int hashes) {
        this.m = positions;
        this.counters = new byte[positions];
        this.scratch = new int[hashes];
    }

    public static CountingBloomFilter forCapacity(int expectedItems, double fpp) {
        int m = BloomFilter.optimalBits(expectedItems, fpp);
        return new CountingBloomFilter(m, BloomFilter.optimalHashes(expectedItems, m));
    }

    public void add(String key) {
        Hashing.positions(key, m, scratch);
        for (int pos : scratch) {
            if (counters[pos] < MAX) counters[pos]++;
        }
    }

    public void remove(String key) {
        Hashing.positions(key, m, scratch);
        for (int pos : scratch) {
            if (counters[pos] > 0 && counters[pos] < MAX) counters[pos]--;
        }
    }

    public boolean mightContain(String key) {
        Hashing.positions(key, m, scratch);
        for (int pos : scratch) {
            if (counters[pos] == 0) return false;
        }
        return true;
    }

    public int maxCounter() {
        int max = 0;
        for (byte c : counters) max = Math.max(max, c);
        return max;
    }

    /** Memória se os contadores de 4 bits fossem empacotados, dois por byte. */
    public long packedSizeInBytes() {
        return (m + 1) / 2;
    }
}
