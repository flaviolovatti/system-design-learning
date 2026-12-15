package systemdesign.caching.tinylfu;

/**
 * Count-Min Sketch com contadores de 4 bits (16 por long), profundidade 4, mais um doorkeeper (filtro de
 * Bloom) na frente e envelhecimento periódico. É o "TinyLFU" do W-TinyLFU: estima a frequência recente de
 * qualquer chave, inclusive das que não estão no cache, gastando poucos bytes por item.
 */
final class FrequencySketch {
    private static final long RESET_MASK = 0x7777_7777_7777_7777L;
    private static final long[] SEEDS = {0x9E3779B97F4A7C15L, 0xC2B2AE3D27D4EB4FL, 0x165667B19E3779F9L, 0xD6E8FEB86659FD93L};

    final int width;            // contadores por linha (potência de 2)
    private final long[][] rows; // 4 linhas, width/16 longs cada
    private final boolean aging;
    private final int sampleSize;
    private final long[] door;   // doorkeeper: bits
    private final int doorBits;
    private int additions;
    int resets;
    long hashes;                 // hashes calculados (para contar o trabalho por acesso, sem medir tempo)

    FrequencySketch(int width, boolean aging, int sampleSize, int doorBits) {
        this.width = ceilPow2(width);
        this.rows = new long[4][this.width / 16];
        this.aging = aging;
        this.sampleSize = sampleSize;
        this.doorBits = doorBits <= 0 ? 0 : ceilPow2(doorBits);
        this.door = this.doorBits == 0 ? null : new long[this.doorBits / 64];
    }

    static int ceilPow2(int x) {
        int p = 16;
        while (p < x) p <<= 1;
        return p;
    }

    static long mix(long x, long seed) {
        x = (x ^ seed) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 31)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 29);
    }

    private int counter(int row, long key) {
        hashes++;
        int idx = (int) (mix(key, SEEDS[row]) & (width - 1));
        return (int) ((rows[row][idx >>> 4] >>> ((idx & 15) << 2)) & 0xF);
    }

    private boolean incrementAt(int row, long key) {
        hashes++;
        int idx = (int) (mix(key, SEEDS[row]) & (width - 1));
        int shift = (idx & 15) << 2;
        long word = rows[row][idx >>> 4];
        if (((word >>> shift) & 0xF) == 15) return false;   // satura em 15
        rows[row][idx >>> 4] = word + (1L << shift);
        return true;
    }

    private boolean doorContains(long key) {
        for (int i = 0; i < 3; i++) {
            hashes++;
            int b = (int) (mix(key, SEEDS[i] + 7) & (doorBits - 1));
            if ((door[b >>> 6] & (1L << (b & 63))) == 0) return false;
        }
        return true;
    }

    private void doorPut(long key) {
        for (int i = 0; i < 3; i++) {
            hashes++;
            int b = (int) (mix(key, SEEDS[i] + 7) & (doorBits - 1));
            door[b >>> 6] |= 1L << (b & 63);
        }
    }

    void increment(long key) {
        if (door != null && !doorContains(key)) {
            doorPut(key);                        // primeira vez na amostra: só marca o doorkeeper
        } else {
            boolean added = false;
            for (int r = 0; r < 4; r++) added |= incrementAt(r, key);
            if (!added) return;
        }
        if (aging && ++additions >= sampleSize) reset();
    }

    int estimate(long key) {
        int min = 15;
        for (int r = 0; r < 4; r++) min = Math.min(min, counter(r, key));
        if (door != null && doorContains(key)) min++;
        return min;
    }

    /** Envelhecimento: divide todos os contadores por 2 e limpa o doorkeeper. */
    void reset() {
        for (long[] row : rows) {
            for (int i = 0; i < row.length; i++) row[i] = (row[i] >>> 1) & RESET_MASK;
        }
        if (door != null) java.util.Arrays.fill(door, 0L);
        additions /= 2;
        resets++;
    }

    long bytes() {
        return rows.length * (long) rows[0].length * 8 + (door == null ? 0 : door.length * 8L);
    }
}
