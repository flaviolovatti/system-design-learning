package systemdesign.caching.lru;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * SINGLE-FLIGHT (request coalescing) — contra o "cache stampede".
 *
 * Problema: uma chave muito acessada expira, e 100 requisições dão miss no mesmo instante.
 * Todas vão ao banco buscar o MESMO valor: 100 consultas iguais, justamente na chave mais quente.
 *
 * Solução: a primeira requisição que dá miss vira a "líder" e carrega o valor; as outras,
 * em vez de irem ao banco, esperam o resultado da líder. 100 misses → 1 consulta.
 *
 *    pedido 1 ─miss─► putIfAbsent(chave, futuro) ✓ ─► banco ─► completa o futuro
 *    pedido 2 ─miss─► putIfAbsent(chave, futuro) ✗ ─► espera o futuro do pedido 1
 *
 * (Nome emprestado do pacote singleflight do Go. Caffeine faz isso sozinho em get(chave, loader).)
 */
public final class SingleFlight<K, V> {

    private final ConcurrentMap<K, CompletableFuture<V>> inFlight = new ConcurrentHashMap<>();

    public V load(K key, Callable<V> loader) {
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> existing = inFlight.putIfAbsent(key, mine);   // atômico: só um vence
        if (existing != null) return existing.join();                       // outra thread já está buscando

        try {
            V value = loader.call();
            mine.complete(value);
            return value;
        } catch (Exception e) {
            mine.completeExceptionally(e);                                  // quem esperava também recebe o erro
            throw new CompletionException(e);
        } finally {
            inFlight.remove(key, mine);                                     // a próxima rodada começa do zero
        }
    }
}
