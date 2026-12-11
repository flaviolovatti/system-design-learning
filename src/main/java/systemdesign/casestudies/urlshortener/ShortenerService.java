package systemdesign.casestudies.urlshortener;

import systemdesign.caching.lru.LruCache;
import systemdesign.partitioning.consistenthashing.ConsistentHashRing;
import systemdesign.partitioning.consistenthashing.HashFunction;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * O caminho de leitura do encurtador, com as peças do caderno:
 *
 *   GET /aB3xK9q → cache LRU (exemplo 09) → shard dono do código (consistent hashing, exemplo 04)
 *                → 301/302 com Location: url longa
 *                → evento de clique numa fila/log (exemplos 13 e 22), processado depois, em lote
 *
 * O banco é simulado: cada shard é um mapa, e a demo conta as leituras e as escritas.
 */
final class ShortenerService {

    record Link(String code, String longUrl, long expiresAtMs) {
    }

    record Redirect(int status, String location) {
    }

    private record Click(String code, String visitor) {
    }

    private final ConsistentHashRing ring = new ConsistentHashRing(HashFunction.md5(), 100);
    private final Map<String, Map<String, Link>> shards = new TreeMap<>();
    final Map<String, Long> shardReads = new TreeMap<>();
    private final LruCache<String, Link> cache;
    private final boolean permanentRedirect;
    private final ArrayDeque<Click> clickLog = new ArrayDeque<>();
    final Map<String, Long> clickCounts = new HashMap<>();
    final Map<String, Set<String>> uniqueVisitors = new HashMap<>();
    long dbWritesForClicks, clicksLogged;

    ShortenerService(int shardCount, int cacheEntries, boolean permanentRedirect) {
        for (int i = 1; i <= shardCount; i++) {
            String s = "shard-" + i;
            ring.addNode(s);
            shards.put(s, new HashMap<>());
            shardReads.put(s, 0L);
        }
        this.cache = cacheEntries > 0 ? new LruCache<>(cacheEntries) : null;
        this.permanentRedirect = permanentRedirect;
    }

    String shardOf(String code) {
        return ring.nodeFor(code);
    }

    void save(Link link) {
        shards.get(shardOf(link.code())).put(link.code(), link);
    }

    boolean exists(String code) {
        return shards.get(shardOf(code)).containsKey(code);
    }

    Link find(String code) {
        return shards.get(shardOf(code)).get(code);
    }

    int linksIn(String shard) {
        return shards.get(shard).size();
    }

    /** O caminho quente: cache primeiro, banco só no miss. O clique vai para a fila, sem esperar. */
    Redirect redirect(String code, String visitor, long nowMs) {
        Link link = cache == null ? null : cache.get(code);
        if (link == null) {
            String shard = shardOf(code);
            shardReads.merge(shard, 1L, Long::sum);
            link = shards.get(shard).get(code);
            if (link == null) return new Redirect(404, null);
            if (cache != null) cache.put(code, link);
        }
        if (link.expiresAtMs() > 0 && nowMs >= link.expiresAtMs()) return new Redirect(410, null);
        clickLog.addLast(new Click(code, visitor));
        clicksLogged++;
        return new Redirect(permanentRedirect ? 301 : 302, link.longUrl());
    }

    /** Consumidor da fila de cliques: soma o lote em memória e faz UMA escrita por código do lote. */
    void drainClicks(int batchSize) {
        while (!clickLog.isEmpty()) {
            Map<String, Long> batch = new HashMap<>();
            for (int i = 0; i < batchSize && !clickLog.isEmpty(); i++) {
                Click c = clickLog.pollFirst();
                batch.merge(c.code(), 1L, Long::sum);
                uniqueVisitors.computeIfAbsent(c.code(), k -> new HashSet<>()).add(c.visitor());
            }
            batch.forEach((code, n) -> clickCounts.merge(code, n, Long::sum));
            dbWritesForClicks += batch.size();     // UPDATE links SET cliques = cliques + n WHERE code = ?
        }
    }

    double cacheHitRatio() {
        return cache == null ? 0 : cache.hitRatio();
    }

    long totalShardReads() {
        return shardReads.values().stream().mapToLong(Long::longValue).sum();
    }
}
