package systemdesign.caching.lru;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Cache LRU (Least Recently Used) com get/put em O(1) e TTL opcional.
 *
 * Duas estruturas trabalhando juntas:
 *   - HashMap<chave, nó>: acha o nó em O(1);
 *   - lista duplamente encadeada: guarda a ORDEM de uso. Mover um nó para a frente ou
 *     tirar o último é O(1) porque cada nó conhece o anterior e o próximo.
 *
 *      head ⇄ [mais recente] ⇄ … ⇄ [menos recente] ⇄ tail      (head e tail são sentinelas)
 *
 *   get(k): acha no mapa → move o nó para logo depois do head → devolve
 *   put(k): novo nó logo depois do head; se passou da capacidade, remove o nó antes do tail
 *
 * As sentinelas eliminam todos os "if (prev == null)" da lista: todo nó real sempre tem
 * anterior e próximo.
 *
 * Concorrência: em LRU até o get ESCREVE (move o nó), então um ReadWriteLock não ajuda; o
 * lock é exclusivo. Isso vira gargalo com muitas threads. Bibliotecas como o Caffeine
 * registram os acessos num buffer e reordenam em lote, para o get não disputar o lock.
 */
public final class LruCache<K, V> {

    private static final class Node<K, V> {
        K key;
        V value;
        long writtenAt;
        Node<K, V> prev, next;
    }

    private final int capacity;
    private final long ttlMillis;                  // 0 = sem expiração
    private final LongSupplier nowMillis;
    private final BiConsumer<K, V> onEvict;
    private final Map<K, Node<K, V>> map = new HashMap<>();
    private final Node<K, V> head = new Node<>(), tail = new Node<>();
    private final ReentrantLock lock = new ReentrantLock();
    private long hits, misses, evictions, expirations;

    public LruCache(int capacity, long ttlMillis, LongSupplier nowMillis, BiConsumer<K, V> onEvict) {
        if (capacity <= 0) throw new IllegalArgumentException("capacidade deve ser > 0");
        this.capacity = capacity;
        this.ttlMillis = ttlMillis;
        this.nowMillis = nowMillis;
        this.onEvict = onEvict;
        head.next = tail;
        tail.prev = head;
    }

    public LruCache(int capacity) {
        this(capacity, 0, System::currentTimeMillis, (k, v) -> {});
    }

    /** Devolve o valor (e marca como usado agora) ou null se não está ou expirou. */
    public V get(K key) {
        lock.lock();
        try {
            Node<K, V> n = map.get(key);
            if (n == null) {
                misses++;
                return null;
            }
            if (ttlMillis > 0 && nowMillis.getAsLong() - n.writtenAt >= ttlMillis) {   // expiração preguiçosa
                unlink(n);
                map.remove(key);
                expirations++;
                misses++;
                return null;
            }
            moveToFront(n);
            hits++;
            return n.value;
        } finally {
            lock.unlock();
        }
    }

    public void put(K key, V value) {
        lock.lock();
        try {
            Node<K, V> n = map.get(key);
            if (n != null) {                         // já existe: atualiza e vira o mais recente
                n.value = value;
                n.writtenAt = nowMillis.getAsLong();
                moveToFront(n);
                return;
            }
            n = new Node<>();
            n.key = key;
            n.value = value;
            n.writtenAt = nowMillis.getAsLong();
            map.put(key, n);
            linkAfterHead(n);
            if (map.size() > capacity) {             // passou: sai o menos recente (antes do tail)
                Node<K, V> lru = tail.prev;
                unlink(lru);
                map.remove(lru.key);
                evictions++;
                onEvict.accept(lru.key, lru.value);
            }
        } finally {
            lock.unlock();
        }
    }

    public void remove(K key) {
        lock.lock();
        try {
            Node<K, V> n = map.remove(key);
            if (n != null) unlink(n);
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- lista encadeada

    private void moveToFront(Node<K, V> n) {
        unlink(n);
        linkAfterHead(n);
    }

    private void linkAfterHead(Node<K, V> n) {
        n.prev = head;
        n.next = head.next;
        head.next.prev = n;
        head.next = n;
    }

    private void unlink(Node<K, V> n) {
        n.prev.next = n.next;
        n.next.prev = n.prev;
        n.prev = n.next = null;
    }

    // ---------------------------------------------------------------- observabilidade

    /** Chaves do mais recente para o menos recente. */
    public List<K> keysMostRecentFirst() {
        lock.lock();
        try {
            List<K> out = new ArrayList<>();
            for (Node<K, V> n = head.next; n != tail; n = n.next) out.add(n.key);
            return out;
        } finally {
            lock.unlock();
        }
    }

    /** Confere que lista e mapa estão consistentes. Usado no teste de concorrência. */
    public boolean checkInvariants() {
        lock.lock();
        try {
            int count = 0;
            for (Node<K, V> n = head.next; n != tail; n = n.next) {
                if (n.next.prev != n || map.get(n.key) != n) return false;
                count++;
            }
            return count == map.size() && count <= capacity;
        } finally {
            lock.unlock();
        }
    }

    public long hits() { return hits; }

    public long misses() { return misses; }

    public long evictions() { return evictions; }

    public long expirations() { return expirations; }

    public double hitRatio() {
        return hits + misses == 0 ? 0 : (double) hits / (hits + misses);
    }
}
