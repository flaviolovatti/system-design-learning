package systemdesign.casestudies.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Anti-entropy com Merkle tree (exemplo 24): duas réplicas comparam árvores de hashes do intervalo que
 * as duas guardam e só trocam as chaves dos buckets onde os hashes diferem.
 */
final class Merkle {

    record Result(int hashesCompared, int bucketsDiffering, int keysSent, int keysFixed) {
    }

    static final int LEAVES = 256;

    private Merkle() {
    }

    static long[] tree(Node node, List<String> keys) {
        long[] t = new long[2 * LEAVES];
        Map<Integer, List<String>> buckets = bucketize(keys);
        for (int b = 0; b < LEAVES; b++) {
            long h = 0;
            for (String k : buckets.getOrDefault(b, List.of())) {
                for (Versioned v : node.read(k)) h += Ring.hash(k + "|" + v.value() + "|" + v.full());
            }
            t[LEAVES + b] = h;
        }
        for (int i = LEAVES - 1; i >= 1; i--) t[i] = Ring.hash(t[2 * i] + ":" + t[2 * i + 1]);
        return t;
    }

    static Map<Integer, List<String>> bucketize(List<String> keys) {
        Map<Integer, List<String>> m = new TreeMap<>();
        for (String k : keys) m.computeIfAbsent((int) Math.floorMod(Ring.hash(k), (long) LEAVES), x -> new ArrayList<>()).add(k);
        return m;
    }

    /** Sincroniza a e b nas chaves {@code shared}: desce na árvore só onde os hashes diferem. */
    static Result sync(Node a, Node b, List<String> shared) {
        long[] ta = tree(a, shared), tb = tree(b, shared);
        int compared = 0;
        List<Integer> diff = new ArrayList<>();
        List<Integer> stack = new ArrayList<>(List.of(1));
        while (!stack.isEmpty()) {
            int i = stack.remove(stack.size() - 1);
            compared++;
            if (ta[i] == tb[i]) continue;
            if (i >= LEAVES) diff.add(i - LEAVES);
            else { stack.add(2 * i); stack.add(2 * i + 1); }
        }
        Map<Integer, List<String>> buckets = bucketize(shared);
        int sent = 0, fixed = 0;
        for (int bkt : diff) {
            for (String k : buckets.getOrDefault(bkt, List.of())) {
                sent += 2;                                   // a manda a sua versão, b manda a dela
                for (Versioned v : new ArrayList<>(a.read(k))) if (b.apply(k, v)) fixed++;
                for (Versioned v : new ArrayList<>(b.read(k))) if (a.apply(k, v)) fixed++;
            }
        }
        return new Result(compared, diff.size(), sent, fixed);
    }
}
