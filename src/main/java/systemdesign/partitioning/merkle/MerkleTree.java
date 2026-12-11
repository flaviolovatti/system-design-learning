package systemdesign.partitioning.merkle;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Árvore de Merkle sobre o ESPAÇO DE CHAVES de uma réplica.
 *
 *  - O espaço de tokens (hash de 64 bits da chave, como no anel do exemplo 04) é dividido em
 *    fanout^profundidade faixas iguais. Cada faixa é uma FOLHA (um bucket).
 *  - Folha = SHA-256 de todas as entradas (chave, valor, timestamp) do bucket, em ordem de chave.
 *  - Nó interno = SHA-256 dos hashes dos filhos.
 *
 * Duas réplicas com os mesmos dados têm a mesma raiz. Se uma única chave difere, o hash da folha dela
 * muda, e isso sobe até a raiz. Para achar onde está a diferença, basta descer só pelos ramos com
 * hashes diferentes: com d chaves diferentes, comparam-se ~d · fanout · profundidade hashes, não N.
 *
 * Construir a árvore exige ler e hashear TODOS os dados da réplica. É por isso que o repair do
 * Cassandra (que constrói a árvore numa "validation compaction") é uma operação pesada.
 */
final class MerkleTree {

    static final int HASH_BYTES = 32;

    final int fanout;
    final int depth;
    final int leaves;
    /** levels[0] = raiz; levels[depth] = folhas. */
    final byte[][][] levels;
    long bytesHashed;
    /** Chaves de cada bucket (índice para a atualização incremental não precisar varrer a réplica). */
    private final List<TreeSet<String>> bucketKeys = new ArrayList<>();
    private final MessageDigest sha;

    private MerkleTree(int fanout, int depth) {
        this.fanout = fanout;
        this.depth = depth;
        this.leaves = (int) Math.pow(fanout, depth);
        this.levels = new byte[depth + 1][][];
        for (int l = 0; l <= depth; l++) levels[l] = new byte[(int) Math.pow(fanout, l)][];
        try {
            this.sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Varre a réplica inteira, distribui as chaves nos buckets e calcula todos os hashes. */
    static MerkleTree build(Replica r, int fanout, int depth) {
        MerkleTree t = new MerkleTree(fanout, depth);
        List<List<Map.Entry<String, Replica.Versioned>>> buckets = new ArrayList<>(t.leaves);
        for (int i = 0; i < t.leaves; i++) buckets.add(new ArrayList<>());
        for (int i = 0; i < t.leaves; i++) t.bucketKeys.add(new TreeSet<>());
        for (Map.Entry<String, Replica.Versioned> e : r.data.entrySet()) {
            int b = t.bucketOf(e.getKey());
            buckets.get(b).add(e);
            t.bucketKeys.get(b).add(e.getKey());
        }
        for (int i = 0; i < t.leaves; i++) t.levels[depth][i] = t.hashBucket(buckets.get(i));
        for (int l = depth - 1; l >= 0; l--) {
            for (int i = 0; i < t.levels[l].length; i++) t.levels[l][i] = t.hashChildren(l, i);
        }
        return t;
    }

    /** Token da chave (hash de 64 bits) → índice da faixa. Faixas contíguas, como os token ranges do Cassandra. */
    int bucketOf(String key) {
        long token = token(key) >>> 1;                       // [0, 2^63)
        return (int) (token / (Long.MAX_VALUE / leaves + 1));
    }

    /**
     * Atualização incremental: depois de uma escrita, recalcula só o bucket da chave e o caminho até a raiz
     * (profundidade + 1 hashes), em vez de varrer tudo. É o que o Riak faz (árvores mantidas a cada escrita).
     */
    void update(Replica r, String key) {
        int b = bucketOf(key);
        bucketKeys.get(b).add(key);
        List<Map.Entry<String, Replica.Versioned>> entries = new ArrayList<>();
        for (String k : bucketKeys.get(b)) {
            Replica.Versioned v = r.data.get(k);
            if (v != null) entries.add(Map.entry(k, v));
        }
        levels[depth][b] = hashBucket(entries);
        int idx = b;
        for (int l = depth - 1; l >= 0; l--) {
            idx /= fanout;
            levels[l][idx] = hashChildren(l, idx);
        }
    }

    byte[] root() {
        return levels[0][0];
    }

    long memoryBytes() {
        long nodes = 0;
        for (byte[][] lv : levels) nodes += lv.length;
        return nodes * HASH_BYTES;
    }

    private byte[] hashBucket(List<Map.Entry<String, Replica.Versioned>> entries) {
        sha.reset();
        for (Map.Entry<String, Replica.Versioned> e : entries) {
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] v = e.getValue().value().getBytes(StandardCharsets.UTF_8);
            sha.update(k);
            sha.update((byte) 0);
            sha.update(v);
            sha.update(longBytes(e.getValue().ts()));
            bytesHashed += k.length + v.length + 9;
        }
        return sha.digest();
    }

    private byte[] hashChildren(int level, int idx) {
        sha.reset();
        for (int c = 0; c < fanout; c++) sha.update(levels[level + 1][idx * fanout + c]);
        bytesHashed += (long) fanout * HASH_BYTES;
        return sha.digest();
    }

    private static byte[] longBytes(long v) {
        byte[] b = new byte[8];
        for (int i = 7; i >= 0; i--) {
            b[i] = (byte) v;
            v >>>= 8;
        }
        return b;
    }

    /** FNV-1a de 64 bits + finalizador do MurmurHash3: espalha bem as chaves pelo espaço de tokens. */
    static long token(String key) {
        long h = 0xcbf29ce484222325L;
        for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }

    static String hex(byte[] h, int bytes) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < bytes; i++) sb.append(String.format("%02x", h[i]));
        return sb.toString();
    }
}
