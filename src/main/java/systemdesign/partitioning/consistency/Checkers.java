package systemdesign.partitioning.consistency;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verificadores de modelos de consistência para históricos de um registrador.
 *
 * LINEARIZÁVEL (Herlihy e Wing): existe uma ordem total das operações que (1) respeita o tempo real —
 * se A terminou antes de B começar, A vem antes — e (2) em que cada leitura devolve a última escrita
 * anterior. A busca é a de Wing e Gong com a memoização de Lowe (a mesma ideia do Knossos, do Jepsen):
 * em cada passo, só pode ser "a próxima" uma operação que começou antes de alguma pendente terminar;
 * e um estado (conjunto já ordenado, valor atual) já visto não precisa ser explorado de novo.
 *
 * SEQUENCIAL (Lamport): igual, mas sem a regra do tempo real — basta respeitar a ordem de cada cliente.
 *
 * CAUSAL e GARANTIAS DE SESSÃO: verificados sobre a relação happened-before formada pela ordem de cada
 * cliente mais "leu de" (a escrita → a leitura que devolveu seu valor). Uma leitura viola a causalidade
 * se devolve uma escrita que, no seu próprio passado causal, já tinha sido sobrescrita.
 */
final class Checkers {

    private Checkers() {
    }

    // ------------------------------------------------------------------ linearizável

    record Linearization(boolean ok, long nodes, boolean gaveUp, List<Op> order) {
    }

    private static final class Search {
        final Op[] ops;
        final int n;
        final boolean memo;
        final long limit;
        final Map<Long, Set<Integer>> seen = new HashMap<>();
        final int[] order;
        long nodes;
        boolean gaveUp;

        Search(List<Op> h, boolean memo, long limit) {
            this.ops = h.toArray(Op[]::new);
            this.n = ops.length;
            this.memo = memo;
            this.limit = limit;
            this.order = new int[n];
        }

        boolean dfs(long mask, int value, int depth) {
            if (depth == n) return true;
            if (++nodes > limit) {
                gaveUp = true;
                return false;
            }
            double minEnd = Double.MAX_VALUE;
            for (int i = 0; i < n; i++) if ((mask & (1L << i)) == 0) minEnd = Math.min(minEnd, ops[i].end());
            for (int i = 0; i < n; i++) {
                if ((mask & (1L << i)) != 0) continue;
                Op o = ops[i];
                if (o.start() > minEnd) continue;              // alguém pendente terminou antes de o começar: não pode ser o próximo
                int next;
                if (o.write()) next = o.value();
                else if (o.value() == value) next = value;
                else continue;                                 // a leitura não bate com o valor atual
                long m2 = mask | (1L << i);
                if (memo && !seen.computeIfAbsent(m2, k -> new HashSet<>()).add(next)) continue;
                order[depth] = i;
                if (dfs(m2, next, depth + 1)) return true;
                if (gaveUp) return false;
            }
            return false;
        }
    }

    static Linearization linearizable(List<Op> h) {
        return linearizable(h, true, 50_000_000L);
    }

    static Linearization linearizable(List<Op> h, boolean memo, long limit) {
        List<Op> ops = Op.normalize(h);
        if (ops.size() > 63) throw new IllegalArgumentException("até 63 operações por histórico");
        Search s = new Search(ops, memo, limit);
        boolean ok = s.dfs(0L, 0, 0);
        List<Op> order = new ArrayList<>();
        if (ok) for (int idx : s.order) order.add(ops.get(idx));
        return new Linearization(ok, s.nodes, s.gaveUp, order);
    }

    /**
     * Contraexemplo mínimo: tira operações uma a uma enquanto o que sobra continua não linearizável
     * (uma escrita sai junto com as leituras do seu valor). O que sobra é o núcleo da anomalia.
     */
    static List<Op> minimalCounterexample(List<Op> h) {
        List<Op> cur = new ArrayList<>(Op.normalize(h));
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int i = 0; i < cur.size(); i++) {
                Op victim = cur.get(i);
                List<Op> trial = new ArrayList<>(cur);
                trial.remove(i);
                // tirar uma escrita leva junto as leituras do seu valor: senão sobraria uma leitura "do nada",
                // que é não linearizável por um motivo trivial e esconde a anomalia de verdade
                if (victim.write()) trial.removeIf(o -> !o.write() && o.value() == victim.value());
                if (!trial.isEmpty() && !linearizable(trial).ok()) {
                    cur = trial;
                    changed = true;
                    break;
                }
            }
        }
        return Op.normalize(cur);
    }

    // ------------------------------------------------------------------ sequencial

    static boolean sequential(List<Op> h) {
        Map<Integer, List<Op>> byClient = new HashMap<>();
        for (Op o : Op.normalize(h)) byClient.computeIfAbsent(o.client(), k -> new ArrayList<>()).add(o);
        List<List<Op>> clients = new ArrayList<>(byClient.values());
        return seqDfs(clients, new int[clients.size()], 0, new HashSet<>());
    }

    private static boolean seqDfs(List<List<Op>> clients, int[] pos, int value, Set<String> seen) {
        boolean done = true;
        for (int c = 0; c < clients.size(); c++) if (pos[c] < clients.get(c).size()) done = false;
        if (done) return true;
        String key = java.util.Arrays.toString(pos) + "|" + value;
        if (!seen.add(key)) return false;
        for (int c = 0; c < clients.size(); c++) {
            if (pos[c] >= clients.get(c).size()) continue;
            Op o = clients.get(c).get(pos[c]);
            int next;
            if (o.write()) next = o.value();
            else if (o.value() == value) next = value;
            else continue;
            pos[c]++;
            if (seqDfs(clients, pos, next, seen)) return true;
            pos[c]--;
        }
        return false;
    }

    // ------------------------------------------------------------------ causal e sessão

    /** Fecho transitivo de happened-before: ordem de cada cliente + "leu de". */
    private static BitSet[] happenedBefore(List<Op> ops) {
        int n = ops.size();
        BitSet[] hb = new BitSet[n];
        for (int i = 0; i < n; i++) hb[i] = new BitSet(n);
        Map<Integer, Integer> writerOf = new HashMap<>();
        for (Op o : ops) if (o.write()) writerOf.put(o.value(), o.id());
        Map<Integer, Integer> lastOfClient = new HashMap<>();
        for (Op o : ops.stream().sorted(java.util.Comparator.comparingDouble(Op::start)).toList()) {
            Integer prev = lastOfClient.put(o.client(), o.id());
            if (prev != null) hb[prev].set(o.id());
            if (!o.write() && o.value() != 0 && writerOf.containsKey(o.value())) hb[writerOf.get(o.value())].set(o.id());
        }
        for (int k = 0; k < n; k++) for (int i = 0; i < n; i++) if (hb[i].get(k)) hb[i].or(hb[k]);
        return hb;
    }

    /** Leitura que veio de qual escrita (−1 = valor inicial; −2 = valor que ninguém escreveu). */
    private static int source(Op r, Map<Integer, Integer> writerOf) {
        if (r.value() == 0) return -1;
        return writerOf.getOrDefault(r.value(), -2);
    }

    /** w1 "é mais velha que" w2 no passado causal: w1 → w2, ou w1 é o valor inicial e w2 uma escrita. */
    private static boolean older(int w1, int w2, BitSet[] hb) {
        if (w2 < 0) return false;
        if (w1 == -1) return true;
        return w1 >= 0 && hb[w1].get(w2);
    }

    static boolean causal(List<Op> h) {
        List<Op> ops = Op.normalize(h);
        BitSet[] hb = happenedBefore(ops);
        for (int i = 0; i < ops.size(); i++) if (hb[i].get(i)) return false;   // ciclo: alguém leu do futuro
        Map<Integer, Integer> writerOf = new HashMap<>();
        for (Op o : ops) if (o.write()) writerOf.put(o.value(), o.id());
        for (Op r : ops) {
            if (r.write()) continue;
            int w = source(r, writerOf);
            if (w == -2) return false;
            for (Op w2 : ops) {
                if (!w2.write() || w2.id() == w) continue;
                if (hb[w2.id()].get(r.id()) && older(w, w2.id(), hb)) return false;   // sobrescrita no passado causal da leitura
            }
        }
        return true;
    }

    /** Read-your-writes: depois de escrever, o cliente não lê nada mais velho que a própria escrita. */
    static boolean readYourWrites(List<Op> h) {
        List<Op> ops = Op.normalize(h);
        BitSet[] hb = happenedBefore(ops);
        Map<Integer, Integer> writerOf = new HashMap<>();
        for (Op o : ops) if (o.write()) writerOf.put(o.value(), o.id());
        for (Op r : ops) {
            if (r.write()) continue;
            int w = source(r, writerOf);
            for (Op own : ops) {
                if (!own.write() || own.client() != r.client() || own.end() > r.start() || own.id() == w) continue;
                if (w == -2 || older(w, own.id(), hb)) return false;
            }
        }
        return true;
    }

    /** Monotonic reads: as leituras de um cliente nunca voltam para algo mais velho do que ele já viu. */
    static boolean monotonicReads(List<Op> h) {
        List<Op> ops = Op.normalize(h);
        BitSet[] hb = happenedBefore(ops);
        Map<Integer, Integer> writerOf = new HashMap<>();
        for (Op o : ops) if (o.write()) writerOf.put(o.value(), o.id());
        Map<Integer, Integer> lastSeen = new HashMap<>();
        for (Op r : ops) {
            if (r.write()) continue;
            int w = source(r, writerOf);
            Integer prev = lastSeen.get(r.client());
            if (prev != null && prev != w && older(w, prev, hb)) return false;
            lastSeen.put(r.client(), w);
        }
        return true;
    }
}
