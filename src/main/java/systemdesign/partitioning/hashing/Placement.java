package systemdesign.partitioning.hashing;

import systemdesign.partitioning.consistenthashing.ConsistentHashRing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Cinco formas de decidir em qual nó mora uma chave. Todas recebem o hash de 64 bits da chave.
 *
 *  - Hash mod N: simples e equilibrado, mas mudar N move quase tudo.
 *  - Anel com vnodes (exemplo 04): move ~1/N, equilíbrio depende do número de vnodes, ocupa memória.
 *  - Rendezvous (HRW): cada nó dá uma nota hash(chave, nó); vence a maior. Sem estrutura, O(N) por consulta.
 *  - Jump consistent hash (Lamping e Veach, 2014): O(log N), zero memória, mas os nós são 0..N-1
 *    e só dá para crescer ou encolher pelo fim.
 *  - Maglev (Google, 2016): tabela de consulta de tamanho primo M; consulta O(1), mudança move um
 *    pouco mais que o mínimo.
 */
interface Placement {

    /** Índice do nó, na lista de nós com que a estratégia foi montada. */
    int node(long keyHash);

    String name();

    /** Bytes de estrutura (aproximado), sem contar a lista de nomes. */
    long memoryBytes();

    // ---------------------------------------------------------------------------------------

    record ModN(int n) implements Placement {
        public int node(long h) {
            return (int) Long.remainderUnsigned(h, n);
        }

        public String name() {
            return "hash mod N";
        }

        public long memoryBytes() {
            return 0;
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Anel do exemplo 04 (ConsistentHashRing), com o mesmo hash rápido no lugar do MD5. */
    final class Ring implements Placement {
        private final ConsistentHashRing ring;
        private final List<String> nodes;
        private final java.util.Map<String, Integer> index = new java.util.HashMap<>();
        private final int vnodes;

        Ring(List<String> nodes, int vnodes) {
            this.nodes = nodes;
            for (int i = 0; i < nodes.size(); i++) index.put(nodes.get(i), i);
            this.vnodes = vnodes;
            this.ring = new ConsistentHashRing(v -> Hash.of(v) >>> 32, vnodes);
            for (String n : nodes) ring.addNode(n);
        }

        public int node(long h) {
            // o anel recebe a chave como texto; passamos o hash já calculado em hexadecimal,
            // e o anel o re-hasheia: o custo extra é igual para todas as chaves
            return index.get(ring.nodeFor(Long.toHexString(h)));
        }

        String nodeName(long h) {
            return ring.nodeFor(Long.toHexString(h));
        }

        List<String> replicas(long h, int k) {
            return ring.nodesFor(Long.toHexString(h), k);
        }

        public String name() {
            return "anel, " + vnodes + " vnodes/nó";
        }

        public long memoryBytes() {
            // TreeMap: ~40 bytes por entrada + Long + referência (estimativa declarada)
            return (long) ring.ringSize() * 64;
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Rendezvous / highest random weight. Com pesos: nota = −w / ln(u), u = hash(chave, nó) em (0,1). */
    final class Rendezvous implements Placement {
        private final long[] seeds;
        private final double[] weights;
        private final boolean weighted;

        Rendezvous(List<String> nodes) {
            this(nodes, null);
        }

        Rendezvous(List<String> nodes, double[] weights) {
            seeds = new long[nodes.size()];
            for (int i = 0; i < seeds.length; i++) seeds[i] = Hash.of(nodes.get(i));
            this.weighted = weights != null;
            this.weights = weights;
        }

        double score(long h, int i) {
            long x = Hash.mix(h ^ seeds[i]);
            if (!weighted) return x;     // comparar como número (o sinal não importa: é a mesma ordem para todos)
            return -weights[i] / Math.log(Hash.unit(x));
        }

        public int node(long h) {
            int best = 0;
            double bestScore = score(h, 0);
            for (int i = 1; i < seeds.length; i++) {
                double s = score(h, i);
                if (s > bestScore) { bestScore = s; best = i; }
            }
            return best;
        }

        /** Os k nós de maior nota: as réplicas da chave. */
        int[] top(long h, int k) {
            Integer[] idx = new Integer[seeds.length];
            double[] sc = new double[seeds.length];
            for (int i = 0; i < idx.length; i++) { idx[i] = i; sc[i] = score(h, i); }
            Arrays.sort(idx, (a, b) -> Double.compare(sc[b], sc[a]));
            int[] out = new int[k];
            for (int i = 0; i < k; i++) out[i] = idx[i];
            return out;
        }

        public String name() {
            return weighted ? "rendezvous com pesos" : "rendezvous (HRW)";
        }

        public long memoryBytes() {
            return seeds.length * 8L;
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Jump consistent hash, como no artigo de Lamping e Veach (2014). */
    record Jump(int n) implements Placement {
        static int bucket(long key, int numBuckets) {
            long b = -1, j = 0;
            while (j < numBuckets) {
                b = j;
                key = key * 2862933555777941757L + 1;
                j = (long) ((b + 1) * ((double) (1L << 31) / (double) ((key >>> 33) + 1)));
            }
            return (int) b;
        }

        public int node(long h) {
            return bucket(h, n);
        }

        public String name() {
            return "jump hash";
        }

        public long memoryBytes() {
            return 0;
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Maglev: cada nó tem uma permutação (offset, skip) da tabela; os nós preenchem a tabela em rodízio. */
    final class Maglev implements Placement {
        static final int M = 65_537;   // primo; o artigo recomenda M bem maior que N
        private final int[] table = new int[M];

        Maglev(List<String> nodes) {
            int n = nodes.size();
            long[] offset = new long[n], skip = new long[n], next = new long[n];
            for (int i = 0; i < n; i++) {
                long h1 = Hash.of(nodes.get(i) + "#offset"), h2 = Hash.of(nodes.get(i) + "#skip");
                offset[i] = Long.remainderUnsigned(h1, M);
                skip[i] = Long.remainderUnsigned(h2, M - 1) + 1;
            }
            Arrays.fill(table, -1);
            int filled = 0;
            while (true) {
                for (int i = 0; i < n; i++) {
                    long c = (offset[i] + next[i] * skip[i]) % M;
                    while (table[(int) c] >= 0) {
                        next[i]++;
                        c = (offset[i] + next[i] * skip[i]) % M;
                    }
                    table[(int) c] = i;
                    next[i]++;
                    if (++filled == M) return;
                }
            }
        }

        public int node(long h) {
            return table[(int) Long.remainderUnsigned(h, M)];
        }

        public String name() {
            return "maglev (M = " + M + ")";
        }

        public long memoryBytes() {
            return M * 4L;
        }
    }

    static List<String> names(int n) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add("n" + i);
        return out;
    }
}
