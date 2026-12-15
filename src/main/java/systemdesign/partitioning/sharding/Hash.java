package systemdesign.partitioning.sharding;

import java.nio.charset.StandardCharsets;

/**
 * Hash de 32 bits para escolher o shard de uma chave: FNV-1a seguido do finalizador do MurmurHash3 (fmix32).
 *
 * O que importa num particionador por hash: ser ESTÁVEL (todo cliente e todo servidor calculam o mesmo shard
 * para a mesma chave, em qualquer versão) e ESPALHAR bem chaves parecidas ("pedido:1001", "pedido:1002").
 * {@code String.hashCode()} não serve: muda de comportamento entre linguagens e agrupa chaves vizinhas.
 *
 * A página docs/partitioning/29-sharding.html usa exatamente a mesma função em JavaScript (Math.imul).
 */
final class Hash {

    private Hash() {
    }

    static int fnv1a32(String s) {
        int h = 0x811c9dc5;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x01000193;
        }
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }

    /** Hash como inteiro sem sinal, em [0, 2^32). */
    static long unsigned(String s) {
        return fnv1a32(s) & 0xffffffffL;
    }

    /** Shard por hash mod N. */
    static int mod(String key, int n) {
        return (int) (unsigned(key) % n);
    }
}
