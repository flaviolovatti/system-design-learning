package systemdesign.partitioning.merkle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Anti-entropy entre duas réplicas em duas etapas:
 *
 *  1. DIFF: B manda a A os hashes de um nível da árvore; A compara e devolve quais nós diferem; B manda
 *     os filhos só desses nós; e assim até as folhas. Cada nível é uma ida e volta de rede.
 *  2. REPARO: para cada bucket diferente, as duas réplicas trocam TODAS as entradas daquele bucket
 *     (o bucket é a menor unidade que a árvore enxerga) e cada uma fica com a versão vencedora de cada chave.
 */
final class AntiEntropy {

    private AntiEntropy() {
    }

    record Diff(int hashesCompared, int roundTrips, long treeBytes, List<Integer> buckets) {
    }

    record Repair(int keysStreamed, long bytesStreamed, int keysFixed, int toA, int toB) {
    }

    static Diff diff(MerkleTree a, MerkleTree b) {
        List<Integer> frontier = List.of(0);
        int compared = 0, rounds = 0;
        long bytes = 0;
        for (int l = 0; l <= a.depth && !frontier.isEmpty(); l++) {
            rounds++;
            List<Integer> next = new ArrayList<>();
            for (int i : frontier) {
                compared++;
                bytes += MerkleTree.HASH_BYTES;
                if (!Arrays.equals(a.levels[l][i], b.levels[l][i])) {
                    if (l == a.depth) next.add(i);
                    else for (int c = 0; c < a.fanout; c++) next.add(i * a.fanout + c);
                }
            }
            frontier = next;
            if (l == a.depth) return new Diff(compared, rounds, bytes, next);
        }
        return new Diff(compared, rounds, bytes, List.of());
    }

    /** Troca o conteúdo dos buckets diferentes e aplica last-write-wins nas duas direções. */
    static Repair repair(Replica a, Replica b, MerkleTree tree, List<Integer> buckets) {
        Set<Integer> wanted = new HashSet<>(buckets);
        Map<String, Replica.Versioned> fromA = inBuckets(a, tree, wanted), fromB = inBuckets(b, tree, wanted);
        int streamed = fromA.size() + fromB.size();
        long bytes = 0;
        for (Map.Entry<String, Replica.Versioned> e : fromA.entrySet()) bytes += e.getValue().sizeBytes(e.getKey());
        for (Map.Entry<String, Replica.Versioned> e : fromB.entrySet()) bytes += e.getValue().sizeBytes(e.getKey());
        int toA = 0, toB = 0;
        Set<String> keys = new TreeSet<>(fromA.keySet());
        keys.addAll(fromB.keySet());
        Set<String> fixed = new HashSet<>();
        for (String k : keys) {
            Replica.Versioned va = fromA.get(k), vb = fromB.get(k);
            if (vb != null && a.apply(k, vb)) { toA++; fixed.add(k); }
            if (va != null && b.apply(k, va)) { toB++; fixed.add(k); }
        }
        return new Repair(streamed, bytes, fixed.size(), toA, toB);
    }

    private static Map<String, Replica.Versioned> inBuckets(Replica r, MerkleTree t, Set<Integer> buckets) {
        Map<String, Replica.Versioned> out = new HashMap<>();
        r.data.forEach((k, v) -> {
            if (buckets.contains(t.bucketOf(k))) out.put(k, v);
        });
        return out;
    }

    /** A alternativa ingênua: uma réplica manda (chave, hash do valor) de TODAS as chaves para a outra comparar. */
    static long naiveBytes(Replica r) {
        long bytes = 0;
        for (String k : r.data.keySet()) bytes += k.length() + MerkleTree.HASH_BYTES;
        return bytes;
    }

    /** Quantas chaves diferem de verdade (para conferir o resultado). */
    static int trueDifferences(Replica a, Replica b) {
        Set<String> keys = new TreeSet<>(a.data.keySet());
        keys.addAll(b.data.keySet());
        int d = 0;
        for (String k : keys) if (!java.util.Objects.equals(a.data.get(k), b.data.get(k))) d++;
        return d;
    }
}
