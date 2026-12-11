package systemdesign.storage.sketches;

import java.nio.charset.StandardCharsets;

/**
 * Hash de 64 bits: FNV-1a sobre os bytes UTF-8, passado pelo finalizador do MurmurHash3 (fmix64).
 *
 * É o mesmo hash do Bloom filter (exemplo 17). O HyperLogLog depende de os bits do hash parecerem
 * aleatórios (a posição do primeiro bit 1 é o que ele mede); o fmix64 espalha bem os bits do FNV.
 * Não é criptográfico: serve para distribuir, não para proteger.
 */
final class Hash64 {

    static final long SEED_1 = 0xcbf29ce484222325L;
    static final long SEED_2 = 0x84222325cbf29ce4L;

    private Hash64() {
    }

    static long hash(String key, long seed) {
        long h = seed;
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        return fmix64(h);
    }

    static long fmix64(long h) {
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }
}
