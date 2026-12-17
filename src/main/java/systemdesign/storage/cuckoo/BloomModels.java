package systemdesign.storage.cuckoo;

/**
 * Os dois Bloom filters usados como régua nos cenários de comparação. O Bloom básico está
 * explicado no exemplo 17; aqui ele só precisa contar falsos positivos e linhas de cache lidas.
 */
final class BloomModels {

    private BloomModels() {
    }

    /** Bloom padrão com double hashing: k bits espalhados pelo array inteiro. */
    static final class Bloom {
        final long mBits;
        final int k;
        private final long[] words;
        long lineReads;     // linhas de cache de 64 bytes (512 bits) distintas lidas nas consultas

        Bloom(long mBits, int k) {
            this.mBits = mBits;
            this.k = k;
            this.words = new long[(int) ((mBits + 63) / 64)];
        }

        void add(String key) {
            long h1 = CuckooHash.hash64(key, CuckooHash.SEED_KEY), h2 = CuckooHash.hash64(key, CuckooHash.SEED_BLOOM_2) | 1;
            for (int i = 0; i < k; i++) {
                long p = Math.floorMod(h1 + i * h2, mBits);
                words[(int) (p >>> 6)] |= 1L << (p & 63);
            }
        }

        boolean contains(String key) {
            long h1 = CuckooHash.hash64(key, CuckooHash.SEED_KEY), h2 = CuckooHash.hash64(key, CuckooHash.SEED_BLOOM_2) | 1;
            long[] seen = new long[k];
            int lines = 0;
            boolean all = true;
            for (int i = 0; i < k; i++) {
                long p = Math.floorMod(h1 + i * h2, mBits);
                long line = p >>> 9;
                boolean fresh = true;
                for (int j = 0; j < lines; j++) if (seen[j] == line) { fresh = false; break; }
                if (fresh) seen[lines++] = line;
                if ((words[(int) (p >>> 6)] & (1L << (p & 63))) == 0) { all = false; break; }   // para no primeiro zero
            }
            lineReads += lines;
            return all;
        }
    }

    /** Bloom em blocos: o hash escolhe um bloco de 512 bits (uma linha de cache) e os k bits ficam dentro dele. */
    static final class Blocked {
        final long blocks;
        final int k;
        private final long[] words;

        Blocked(long mBits, int k) {
            this.blocks = Math.max(1, mBits / 512);
            this.k = k;
            this.words = new long[(int) (blocks * 8)];
        }

        void add(String key) {
            long h1 = CuckooHash.hash64(key, CuckooHash.SEED_KEY), h2 = CuckooHash.hash64(key, CuckooHash.SEED_BLOOM_2) | 1;
            long base = Long.remainderUnsigned(h1, blocks) * 512;
            for (int i = 0; i < k; i++) {
                long p = base + Math.floorMod((h1 >>> 32) + i * h2, 512);
                words[(int) (p >>> 6)] |= 1L << (p & 63);
            }
        }

        boolean contains(String key) {
            long h1 = CuckooHash.hash64(key, CuckooHash.SEED_KEY), h2 = CuckooHash.hash64(key, CuckooHash.SEED_BLOOM_2) | 1;
            long base = Long.remainderUnsigned(h1, blocks) * 512;
            for (int i = 0; i < k; i++) {
                long p = base + Math.floorMod((h1 >>> 32) + i * h2, 512);
                if ((words[(int) (p >>> 6)] & (1L << (p & 63))) == 0) return false;
            }
            return true;
        }
    }
}
