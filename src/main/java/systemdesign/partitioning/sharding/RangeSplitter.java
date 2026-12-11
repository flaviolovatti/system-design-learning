package systemdesign.partitioning.sharding;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Faixas que se dividem sozinhas (split dinâmico), como as regions do HBase, os ranges do CockroachDB
 * e as partições do DynamoDB.
 *
 * Começa com UMA faixa cobrindo todas as chaves. Quando uma faixa passa de {@code maxKeys}, ela é cortada
 * na chave mediana e vira duas. Onde entram mais chaves, nascem mais faixas: o particionamento se adapta
 * à distribuição real dos dados, sem ninguém escolher os pontos de corte.
 *
 * Cada faixa vira uma unidade de movimentação: o balanceador pode mandar faixas para nós diferentes.
 */
final class RangeSplitter {

    private final int maxKeys;
    /** Início de cada faixa → chaves dela. A primeira faixa começa em "" (antes de qualquer chave). */
    private final TreeMap<String, TreeSet<String>> ranges = new TreeMap<>();
    int splits;

    RangeSplitter(int maxKeys) {
        this.maxKeys = maxKeys;
        ranges.put("", new TreeSet<>());
    }

    void insert(String key) {
        var range = ranges.floorEntry(key);
        TreeSet<String> keys = range.getValue();
        keys.add(key);
        if (keys.size() > maxKeys) split(range.getKey(), keys);
    }

    private void split(String start, TreeSet<String> keys) {
        List<String> sorted = new ArrayList<>(keys);
        String median = sorted.get(sorted.size() / 2);
        TreeSet<String> upper = new TreeSet<>(keys.tailSet(median, true));
        keys.removeAll(upper);
        ranges.put(median, upper);
        splits++;
    }

    int rangeCount() {
        return ranges.size();
    }

    /** Quantas faixas começam dentro do prefixo (para ver onde as faixas se concentraram). */
    int rangesStartingWith(String prefix) {
        return (int) ranges.keySet().stream().filter(k -> k.startsWith(prefix)).count();
    }

    List<Integer> sizes() {
        return ranges.values().stream().map(TreeSet::size).toList();
    }
}
