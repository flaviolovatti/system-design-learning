package systemdesign.storage.sketches;

/**
 * HyperLogLog (Flajolet et al., 2007): estima QUANTOS ELEMENTOS DISTINTOS passaram, com memória fixa.
 *
 * A intuição: num hash aleatório, ver k zeros seguidos no começo tem chance 1/2^k. Se o maior número
 * de zeros à esquerda que você já viu é 20, provavelmente passaram uns 2^20 elementos distintos.
 * Repetir um elemento não muda nada: o hash é o mesmo, o número de zeros é o mesmo.
 *
 * Uma medição só é muito ruidosa. Então o HLL divide os hashes em m = 2^p "baldes" (registradores):
 *  - os primeiros p bits do hash escolhem o registrador;
 *  - o resto do hash dá o rank = posição do primeiro bit 1 (zeros à esquerda + 1);
 *  - cada registrador guarda o MAIOR rank que já viu (cabe em 6 bits).
 * A estimativa junta os m registradores com uma média harmônica, que tolera registradores "sortudos":
 *   E = α·m² / Σ 2^(−M[j])
 * O erro padrão é ≈ 1,04/√m: com p = 14 (16.384 registradores, 12 KB), ~0,8%, para 1 mil ou 1 bilhão.
 *
 * Correção para poucos elementos: com muitos registradores ainda em 0, a fórmula erra. Aí usa-se
 * "linear counting": E = m·ln(m / registradores_zerados).
 */
public class HyperLogLog {

    private final int p;
    private final int m;
    private final byte[] registers;

    public HyperLogLog(int precision) {
        if (precision < 4 || precision > 18) throw new IllegalArgumentException("precisão entre 4 e 18");
        this.p = precision;
        this.m = 1 << precision;
        this.registers = new byte[m];
    }

    public void add(String key) {
        long h = Hash64.hash(key, Hash64.SEED_1);
        int idx = index(h);
        int r = rank(h);
        if (r > registers[idx]) registers[idx] = (byte) r;   // guarda só o máximo
    }

    int index(long h) {
        return (int) (h >>> (64 - p));                         // os primeiros p bits
    }

    int rank(long h) {
        long rest = h << p;                                    // o que sobra depois do índice
        return Math.min(Long.numberOfLeadingZeros(rest), 64 - p) + 1;
    }

    /** Estimativa com a correção de linear counting para cardinalidades pequenas. */
    public double estimate() {
        double raw = rawEstimate();
        int zeros = zeroRegisters();
        if (raw <= 2.5 * m && zeros > 0) return m * Math.log((double) m / zeros);
        return raw;
    }

    /** A fórmula da média harmônica, sem nenhuma correção. */
    public double rawEstimate() {
        double sum = 0;
        for (byte r : registers) sum += Math.pow(2, -r);
        return alpha() * m * m / sum;
    }

    double alpha() {
        return switch (m) {
            case 16 -> 0.673;
            case 32 -> 0.697;
            case 64 -> 0.709;
            default -> 0.7213 / (1 + 1.079 / m);
        };
    }

    int zeroRegisters() {
        int z = 0;
        for (byte r : registers) if (r == 0) z++;
        return z;
    }

    /** União: o máximo registrador a registrador é exatamente o HLL de todos os elementos dos dois. */
    public HyperLogLog merge(HyperLogLog other) {
        if (other.p != p) throw new IllegalArgumentException("precisões diferentes");
        HyperLogLog u = new HyperLogLog(p);
        for (int i = 0; i < m; i++) u.registers[i] = (byte) Math.max(registers[i], other.registers[i]);
        return u;
    }

    public static double standardError(int precision) {
        return 1.04 / Math.sqrt(1 << precision);
    }

    public int registers() {
        return m;
    }

    int register(int i) {
        return registers[i];
    }

    /** Memória com registradores de 6 bits (como o Redis): 12 KB para p = 14. */
    public long sizeInBytes() {
        return (long) m * 6 / 8;
    }
}
