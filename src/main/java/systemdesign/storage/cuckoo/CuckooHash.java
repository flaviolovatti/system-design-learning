package systemdesign.storage.cuckoo;

import java.nio.charset.StandardCharsets;

/**
 * Hashes do cuckoo filter: um único hash de 64 bits por chave dá o bucket primário (bits baixos)
 * e o fingerprint (bits altos). O bucket alternativo depende só do bucket atual e do fingerprint:
 *
 *   i2 = i1 XOR (hash(fp) mod m)
 *
 * É o "partial-key cuckoo hashing" de Fan et al. (2014). Como o XOR é a própria inversa,
 * alt(alt(i, fp), fp) == i: dá para mover um fingerprint de um bucket para o outro sem conhecer a chave.
 * Isso só vale com m potência de 2 (a máscara mantém o XOR dentro da tabela).
 *
 * O hash é o mesmo da página 17 (FNV-1a de 64 bits + fmix64 do MurmurHash3), reproduzido
 * bit a bit no JavaScript do simulador. Não é criptográfico.
 */
final class CuckooHash {

    static final long SEED_KEY = 0xcbf29ce484222325L;
    static final long SEED_BLOOM_2 = 0x84222325cbf29ce4L;

    private CuckooHash() {
    }

    static long hash64(String key, long seed) {
        return fmix64(fnv1a(key.getBytes(StandardCharsets.UTF_8), seed));
    }

    /** Fingerprint de f bits tirado da metade alta do hash; zero é reservado para "slot vazio". */
    static int fingerprint(long h, int f) {
        int fp = (int) ((h >>> 32) & ((1L << f) - 1));
        return fp == 0 ? 1 : fp;
    }

    /** Bucket primário: bits baixos do hash (m é potência de 2). */
    static int index1(long h, int m) {
        return (int) (h & (m - 1));
    }

    /** Bucket alternativo: só depende do bucket atual e do fingerprint. */
    static int alt(int i, int fp, int m) {
        return i ^ (int) (fmix64(fp) & (m - 1));
    }

    static long fnv1a(byte[] bytes, long seed) {
        long h = seed;
        for (byte b : bytes) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }

    static long fmix64(long h) {
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    /** SplitMix64: gerador pequeno e determinístico para escolher a vítima de cada kick. */
    static final class SplitMix {
        private long s;

        SplitMix(long seed) {
            s = seed;
        }

        long next() {
            long z = (s += 0x9e3779b97f4a7c15L);
            z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
            z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
            return z ^ (z >>> 31);
        }

        int below(int n) {
            return (int) Long.remainderUnsigned(next(), n);
        }
    }
}
