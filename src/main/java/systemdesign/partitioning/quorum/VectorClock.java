package systemdesign.partitioning.quorum;

import java.util.Map;
import java.util.TreeMap;

/**
 * VECTOR CLOCK — detecta se duas versões são uma continuação da outra ou CONCORRENTES.
 *
 * Cada versão carrega um contador por nó que a modificou: {A:2, B:1}. Ao escrever pelo nó X,
 * parte-se do relógio da versão LIDA e incrementa-se X.
 *
 *   v1 = {A:1}          v2 = {A:1, B:1}   → v2 descende de v1 (todos os contadores ≥): v2 substitui v1
 *   v3 = {A:2}          v4 = {A:1, B:1}   → nenhum domina o outro: CONCORRENTES, os dois ficam
 *
 * Versões concorrentes são guardadas lado a lado ("siblings") e a aplicação decide como juntar
 * (no carrinho da Amazon do artigo do Dynamo: união dos itens). Nada se perde em silêncio,
 * diferente do LWW.
 */
public record VectorClock(Map<String, Long> counters) {

    public enum Order { BEFORE, AFTER, EQUAL, CONCURRENT }

    public static VectorClock empty() {
        return new VectorClock(new TreeMap<>());
    }

    /** Nova versão escrita pelo nó {@code node} a partir desta. */
    public VectorClock increment(String node) {
        Map<String, Long> c = new TreeMap<>(counters);
        c.merge(node, 1L, Long::sum);
        return new VectorClock(c);
    }

    /** O relógio que descende dos dois (usado ao resolver um conflito). */
    public VectorClock merge(VectorClock o) {
        Map<String, Long> c = new TreeMap<>(counters);
        o.counters.forEach((k, v) -> c.merge(k, v, Math::max));
        return new VectorClock(c);
    }

    public Order compare(VectorClock o) {
        boolean less = false, greater = false;
        TreeMap<String, Long> all = new TreeMap<>(counters);
        o.counters.forEach(all::putIfAbsent);
        for (String k : all.keySet()) {
            long a = counters.getOrDefault(k, 0L), b = o.counters.getOrDefault(k, 0L);
            if (a < b) less = true;
            if (a > b) greater = true;
        }
        if (less && greater) return Order.CONCURRENT;
        if (less) return Order.BEFORE;
        if (greater) return Order.AFTER;
        return Order.EQUAL;
    }

    @Override
    public String toString() {
        return counters.toString().replace("=", ":");
    }
}
