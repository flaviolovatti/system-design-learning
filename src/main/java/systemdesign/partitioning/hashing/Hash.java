package systemdesign.partitioning.hashing;

import java.nio.charset.StandardCharsets;

/**
 * Hash de 64 bits estável e rápido (FNV-1a + finalizador do MurmurHash3), usado por todas as estratégias.
 *
 * Todas usam o MESMO hash da chave, para que a comparação meça só a estratégia de posicionamento.
 * Não é criptográfico: serve para espalhar, não para proteger.
 */
final class Hash {

    private Hash() {
    }

    static long of(String s) {
        long h = 0xcbf29ce484222325L;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (byte x : b) {
            h ^= (x & 0xff);
            h *= 0x100000001b3L;
        }
        return mix(h);
    }

    /** fmix64 do MurmurHash3: espalha bem os bits de um valor de 64 bits. */
    static long mix(long h) {
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    /** Número em (0, 1) a partir de 53 bits do hash (nunca 0, para o log da versão com pesos). */
    static double unit(long h) {
        return ((h >>> 11) + 0.5) / (double) (1L << 53);
    }
}
