package systemdesign.caching.cachecluster;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.function.IntFunction;
import systemdesign.partitioning.consistenthashing.ConsistentHashRing;
import systemdesign.partitioning.consistenthashing.HashFunction;

/**
 * Três formas de o cliente decidir qual nó guarda a chave "user:&lt;id&gt;".
 * Todas devolvem um vetor dono[id] com o índice do nó, para a simulação não recalcular hash a cada pedido.
 */
final class Routing {

    static final int SLOTS = 16_384;
    static final HashFunction MD5 = HashFunction.md5();

    private Routing() {
    }

    static String key(int id) {
        return "user:" + id;
    }

    // ------------------------------------------------------------------ hash % N (o ingênuo)

    static int[] modulo(int keys, int nodes) {
        return modulo(keys, nodes, Routing::key);
    }

    static int[] modulo(int keys, int nodes, IntFunction<String> name) {
        int[] owner = new int[keys];
        for (int id = 0; id < keys; id++) owner[id] = (int) (MD5.hash(name.apply(id)) % nodes);
        return owner;
    }

    // ------------------------------------------------------------------ anel (ketama, exemplo 04)

    static ConsistentHashRing ring(int nodes, int vnodes) {
        ConsistentHashRing ring = new ConsistentHashRing(MD5, vnodes);
        for (int i = 0; i < nodes; i++) ring.addNode("n" + i);
        return ring;
    }

    static int[] owners(ConsistentHashRing ring, int keys) {
        return owners(ring, keys, Routing::key);
    }

    static int[] owners(ConsistentHashRing ring, int keys, IntFunction<String> name) {
        int[] owner = new int[keys];
        for (int id = 0; id < keys; id++) owner[id] = Integer.parseInt(ring.nodeFor(name.apply(id)).substring(1));
        return owner;
    }

    // ------------------------------------------------------------------ 16.384 slots (Redis Cluster)

    /** CRC16-CCITT (XMODEM), o mesmo do Redis Cluster: slot = crc16(chave) mod 16384. */
    static int crc16(byte[] b) {
        int crc = 0;
        for (byte x : b) {
            crc ^= (x & 0xFF) << 8;
            for (int i = 0; i < 8; i++) crc = (crc & 0x8000) != 0 ? (crc << 1) ^ 0x1021 : crc << 1;
            crc &= 0xFFFF;
        }
        return crc;
    }

    /** Hash tag: se a chave tem {...}, só o trecho entre chaves entra no hash (agrupa chaves no mesmo slot). */
    static int slot(String key) {
        int open = key.indexOf('{');
        if (open >= 0) {
            int close = key.indexOf('}', open + 1);
            if (close > open + 1) key = key.substring(open + 1, close);
        }
        return crc16(key.getBytes(StandardCharsets.UTF_8)) % SLOTS;
    }

    /** Tabela slot → nó com faixas contíguas, como o redis-cli --cluster create distribui. */
    static int[] slotTable(int nodes) {
        int[] table = new int[SLOTS];
        for (int s = 0; s < SLOTS; s++) table[s] = (int) ((long) s * nodes / SLOTS);
        return table;
    }

    /** Rebalanceamento ao entrar um nó: cada nó antigo cede a mesma quantidade de slots ao novo. */
    static int[] addNodeToSlots(int[] table, int oldNodes) {
        int[] t = Arrays.copyOf(table, table.length);
        int target = SLOTS / (oldNodes + 1);
        int perNode = target / oldNodes;
        int[] given = new int[oldNodes];
        for (int s = 0; s < SLOTS; s++) {
            int n = t[s];
            if (n < oldNodes && given[n] < perNode) {
                t[s] = oldNodes;
                given[n]++;
            }
        }
        return t;
    }

    static int[] slotsOfKeys(int keys) {
        return slotsOfKeys(keys, Routing::key);
    }

    static int[] slotsOfKeys(int keys, IntFunction<String> name) {
        int[] slot = new int[keys];
        for (int id = 0; id < keys; id++) slot[id] = slot(name.apply(id));
        return slot;
    }

    static int[] owners(int[] slotOfKey, int[] table) {
        int[] owner = new int[slotOfKey.length];
        for (int id = 0; id < owner.length; id++) owner[id] = table[slotOfKey[id]];
        return owner;
    }
}
