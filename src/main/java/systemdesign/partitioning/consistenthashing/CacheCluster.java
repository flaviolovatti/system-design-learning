package systemdesign.partitioning.consistenthashing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Um cluster de cache distribuído simulado (pense em vários memcached/Redis independentes).
 *
 * O cliente decide sozinho em qual nó cada chave mora, usando um {@link NodeLocator}.
 * Os nós não conversam entre si e não sabem nada de particionamento. É exatamente o
 * caso em que consistent hashing faz mais diferença: quando a topologia muda, uma chave
 * que "mudou de nó" vira cache miss, porque o novo dono não tem o valor.
 */
public final class CacheCluster {

    private final NodeLocator locator;
    private final Map<String, Map<String, String>> nodes = new LinkedHashMap<>();
    private long hits, misses;

    public CacheCluster(NodeLocator locator) {
        this.locator = locator;
    }

    public void addNode(String node) {
        nodes.put(node, new ConcurrentHashMap<>());   // nó novo começa vazio
        locator.addNode(node);
    }

    public void removeNode(String node) {
        locator.removeNode(node);
        nodes.remove(node);                           // é cache: os dados do nó se perdem
    }

    public void put(String key, String value) {
        nodes.get(locator.nodeFor(key)).put(key, value);
    }

    /** Lê a chave; em caso de miss, "busca no banco" e popula o nó dono (cache-aside). */
    public String get(String key) {
        Map<String, String> store = nodes.get(locator.nodeFor(key));
        String value = store.get(key);
        if (value != null) {
            hits++;
            return value;
        }
        misses++;
        value = "db:" + key;
        store.put(key, value);
        return value;
    }

    public double hitRate() {
        return hits + misses == 0 ? 0 : (double) hits / (hits + misses);
    }

    public void resetStats() {
        hits = misses = 0;
    }

    public Map<String, Integer> keysPerNode() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        nodes.forEach((node, store) -> counts.put(node, store.size()));
        return counts;
    }

    public String locatorName() {
        return locator.name();
    }
}
