package systemdesign.storage.bloomfilter;

/**
 * Bloom filter: um conjunto que responde "com certeza NÃO está" ou "TALVEZ esteja".
 *
 * Estrutura: um array de m bits, todos 0, e k funções de hash.
 *  - add(x): liga os k bits nas posições h_1(x)..h_k(x).
 *  - mightContain(x): se algum dos k bits está 0, x nunca foi adicionado (resposta certa).
 *    Se todos estão 1, x provavelmente foi adicionado, mas pode ser que outros elementos
 *    tenham ligado exatamente esses bits: é o FALSO POSITIVO.
 *
 * Nunca há falso negativo, porque bits só são ligados, nunca desligados. Pelo mesmo motivo,
 * não dá para remover um elemento (ver {@link CountingBloomFilter}).
 *
 * Com n elementos, a chance de um bit continuar 0 é (1 − 1/m)^(kn) ≈ e^(−kn/m), e a taxa de
 * falso positivo é p ≈ (1 − e^(−kn/m))^k. Para uma taxa desejada p, o ótimo é:
 *   m = −n·ln(p) / (ln 2)²   (≈ 9,6 bits por elemento para p = 1%)
 *   k = (m/n)·ln 2           (≈ 7 hashes para p = 1%)
 * O tamanho NÃO depende do tamanho das chaves: uma URL de 200 bytes custa os mesmos 9,6 bits.
 */
public class BloomFilter {

    private final long[] words;
    private final int m;
    private final int k;
    private final int[] scratch;
    private int added;

    public BloomFilter(int bits, int hashes) {
        if (bits <= 0 || hashes <= 0) throw new IllegalArgumentException("bits e hashes devem ser > 0");
        this.m = bits;
        this.k = hashes;
        this.words = new long[(bits + 63) / 64];
        this.scratch = new int[hashes];
    }

    /** Dimensiona o filtro para {@code expectedItems} elementos com taxa de falso positivo {@code fpp}. */
    public static BloomFilter forCapacity(int expectedItems, double fpp) {
        int m = optimalBits(expectedItems, fpp);
        return new BloomFilter(m, optimalHashes(expectedItems, m));
    }

    public static int optimalBits(long n, double p) {
        return (int) Math.ceil(-n * Math.log(p) / (Math.log(2) * Math.log(2)));
    }

    public static int optimalHashes(long n, long m) {
        return Math.max(1, (int) Math.round((double) m / n * Math.log(2)));
    }

    /** Taxa de falso positivo teórica com n elementos: (1 − e^(−kn/m))^k. */
    public static double theoreticalFpp(long m, int k, long n) {
        return Math.pow(1 - Math.exp(-(double) k * n / m), k);
    }

    public void add(String key) {
        Hashing.positions(key, m, scratch);
        for (int pos : scratch) {
            words[pos >>> 6] |= 1L << pos;          // liga o bit (pos % 64 implícito no shift)
        }
        added++;
    }

    public boolean mightContain(String key) {
        Hashing.positions(key, m, scratch);
        for (int pos : scratch) {
            if ((words[pos >>> 6] & (1L << pos)) == 0) {
                return false;                          // um bit 0 basta: com certeza não está
            }
        }
        return true;                                   // todos 1: talvez esteja
    }

    /** As k posições de uma chave (para a demo mostrar quais bits ela usa). */
    public int[] positionsOf(String key) {
        int[] out = new int[k];
        Hashing.positions(key, m, out);
        return out;
    }

    public boolean bit(int pos) {
        return (words[pos >>> 6] & (1L << pos)) != 0;
    }

    public int bitCount() {
        int c = 0;
        for (long w : words) c += Long.bitCount(w);
        return c;
    }

    /** Fração de bits ligados. Com o filtro bem dimensionado, fica perto de 50%. */
    public double fillRatio() {
        return (double) bitCount() / m;
    }

    /** Falso positivo esperado agora, a partir dos bits realmente ligados: (bits ligados / m)^k. */
    public double currentFpp() {
        return Math.pow(fillRatio(), k);
    }

    /**
     * Estima quantos elementos distintos foram adicionados olhando só os bits
     * (Swamidass e Baldi, 2007): n ≈ −(m/k)·ln(1 − X/m), com X = bits ligados.
     */
    public double estimatedCount() {
        double x = bitCount();
        if (x >= m) return Double.POSITIVE_INFINITY;
        return -((double) m / k) * Math.log(1 - x / m);
    }

    /**
     * União: o OR bit a bit de dois filtros com o mesmo m, k e hash é exatamente o filtro
     * que se teria adicionando os dois conjuntos. Barato de mandar pela rede e de combinar.
     */
    public BloomFilter union(BloomFilter other) {
        if (other.m != m || other.k != k) throw new IllegalArgumentException("filtros com m ou k diferentes");
        BloomFilter u = new BloomFilter(m, k);
        for (int i = 0; i < words.length; i++) u.words[i] = words[i] | other.words[i];
        u.added = added + other.added;
        return u;
    }

    /** Desliga os k bits de uma chave. ERRADO de propósito: a demo usa para mostrar o falso negativo. */
    void unsafeRemove(String key) {
        Hashing.positions(key, m, scratch);
        for (int pos : scratch) words[pos >>> 6] &= ~(1L << pos);
    }

    public int bits() {
        return m;
    }

    public int hashes() {
        return k;
    }

    public int added() {
        return added;
    }

    public long sizeInBytes() {
        return words.length * 8L;
    }
}
