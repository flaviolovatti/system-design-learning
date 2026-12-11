package systemdesign.casestudies.kvstore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Anel de consistent hashing com nós virtuais (exemplo 04).
 * A lista de preferência de uma chave são os primeiros nós FÍSICOS distintos andando no sentido horário.
 */
final class Ring {

    private final TreeMap<Long, String> ring = new TreeMap<>();
    final int vnodes;

    Ring(int vnodes) {
        this.vnodes = vnodes;
    }

    void add(String node) {
        for (int i = 0; i < vnodes; i++) ring.put(hash(node + "#" + i), node);
    }

    void remove(String node) {
        ring.values().removeIf(n -> n.equals(node));
    }

    /** Todos os nós distintos em ordem a partir da chave (os N primeiros são os donos; os seguintes, substitutos). */
    List<String> walk(String key) {
        List<String> out = new ArrayList<>();
        long h = hash(key);
        for (Map.Entry<Long, String> e : ring.tailMap(h, true).entrySet()) addDistinct(out, e.getValue());
        for (Map.Entry<Long, String> e : ring.headMap(h, false).entrySet()) addDistinct(out, e.getValue());
        return out;
    }

    List<String> preferenceList(String key, int n) {
        List<String> w = walk(key);
        return w.subList(0, Math.min(n, w.size()));
    }

    private static void addDistinct(List<String> out, String n) {
        if (!out.contains(n)) out.add(n);
    }

    static long hash(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33; h *= 0xff51afd7ed558ccdL; h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53L; h ^= h >>> 33;
        return h;
    }
}
