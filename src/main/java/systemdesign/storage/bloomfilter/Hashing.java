package systemdesign.storage.bloomfilter;

import java.nio.charset.StandardCharsets;

/**
 * As k posições de um elemento no filtro, calculadas com só DUAS funções de hash.
 *
 * Calcular k hashes independentes seria caro. Kirsch e Mitzenmacher (2006) mostraram que
 * g_i(x) = h1(x) + i·h2(x)  (mod m), para i = 0..k-1,
 * tem a mesma taxa de falso positivo assintótica que k hashes independentes. É o que Guava,
 * Cassandra e RocksDB usam.
 *
 * h1 e h2 saem de um FNV-1a de 64 bits passado pelo finalizador do MurmurHash3 (fmix64),
 * que espalha bem os bits. Não é um hash criptográfico: serve para distribuir, não para proteger.
 */
final class Hashing {

    private Hashing() {
    }

    /** Preenche {@code out} com as k posições de {@code key} num array de {@code m} bits. */
    static void positions(String key, long m, int[] out) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        long h1 = fmix64(fnv1a(bytes, 0xcbf29ce484222325L));
        long h2 = fmix64(fnv1a(bytes, 0x84222325cbf29ce4L)) | 1;   // ímpar: nunca zero
        for (int i = 0; i < out.length; i++) {
            out[i] = (int) Math.floorMod(h1 + i * h2, m);
        }
    }

    private static long fnv1a(byte[] bytes, long seed) {
        long h = seed;
        for (byte b : bytes) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static long fmix64(long h) {
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }
}
