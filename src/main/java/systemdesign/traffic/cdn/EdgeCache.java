package systemdesign.traffic.cdn;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * O cache de um PoP (ponto de presença): LRU com capacidade fixa e um prazo de validade por objeto.
 *
 * Cada entrada guarda a versão do objeto que veio da origem, quando chegou e até quando vale (TTL).
 * Uma entrada vencida não some: com stale-while-revalidate ou stale-if-error ela ainda pode ser
 * servida enquanto o PoP busca uma versão nova, ou enquanto a origem está fora do ar.
 */
final class EdgeCache {

    static final class Entry {
        long version;
        double storedAt;
        double expiresAt;

        Entry(long version, double storedAt, double expiresAt) {
            this.version = version;
            this.storedAt = storedAt;
            this.expiresAt = expiresAt;
        }

        boolean fresh(double now) {
            return now < expiresAt;
        }
    }

    private final int capacity;
    private final LinkedHashMap<Object, Entry> map;
    long evictions;

    EdgeCache(int capacity) {
        this.capacity = capacity;
        this.map = new LinkedHashMap<>(Math.min(capacity, 1 << 20) * 2, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, EdgeCache.Entry> eldest) {
                if (size() > EdgeCache.this.capacity) {
                    evictions++;
                    return true;
                }
                return false;
            }
        };
    }

    /** Devolve a entrada (fresca ou vencida) ou null; conta como uso recente para o LRU. */
    Entry lookup(Object key) {
        return map.get(key);
    }

    Entry store(Object key, long version, double now, double ttl) {
        Entry e = new Entry(version, now, now + ttl);
        map.put(key, e);
        return e;
    }

    /** Purge: tira o objeto do PoP. O próximo pedido vai à origem. */
    boolean purge(Object key) {
        return map.remove(key) != null;
    }

    int size() {
        return map.size();
    }
}
