package systemdesign.storage.lsmtree;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Estratégias de compaction: como as SSTables são organizadas e quando são reescritas.
 *
 * Sem compaction, cada flush cria mais uma tabela e as leituras ficam cada vez mais lentas, as
 * versões velhas nunca saem do disco e os tombstones se acumulam. Compaction é juntar tabelas
 * (merge k-way), ficar só com a versão mais nova de cada chave e gravar o resultado em tabelas
 * novas. Cada estratégia troca um tipo de amplificação por outro.
 */
public interface Compaction {

    /** Recebe a tabela recém-gravada pelo flush e compacta o que for preciso. */
    void onFlush(SSTable t, LsmTree tree);

    /** Tabelas que podem conter a chave, da mais nova para a mais antiga. */
    List<SSTable> readOrder(String key);

    /** Todas as tabelas, da mais nova para a mais antiga. */
    List<SSTable> all();

    /** Compaction completa (major): junta tudo e descarta todos os tombstones. */
    void compactAll(LsmTree tree);

    String name();

    String shape();

    // ---------------------------------------------------------------------------------------

    /** Nenhuma compaction: só acumula tabelas. Serve de linha de base. */
    final class None implements Compaction {
        private final List<SSTable> tables = new ArrayList<>();   // mais nova primeiro

        public void onFlush(SSTable t, LsmTree tree) {
            tables.add(0, t);
        }

        public List<SSTable> readOrder(String key) {
            return tables.stream().filter(t -> t.coversKey(key)).toList();
        }

        public List<SSTable> all() {
            return List.copyOf(tables);
        }

        public void compactAll(LsmTree tree) {
            List<Entry> merged = MergingIterator.mergeAll(tables, e -> true);
            tables.clear();
            if (!merged.isEmpty()) tables.add(tree.writeCompacted(merged, 0));
        }

        public String name() {
            return "sem compaction";
        }

        public String shape() {
            return tables.size() + " tabelas";
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Size-tiered (padrão do Cassandra, "universal" no RocksDB): quando há {@code threshold} tabelas
     * de tamanho parecido, elas viram uma só, que sobe para o próximo nível de tamanho (tier).
     *
     * Cada byte é reescrito uma vez por tier: amplificação de ESCRITA baixa. Em troca, uma mesma chave
     * pode ter versões em todas as tabelas (leitura consulta todas) e versões velhas esperam até as
     * tabelas grandes se juntarem (ESPAÇO alto: no pior caso, a compaction precisa de espaço livre igual
     * ao tamanho dos dados).
     */
    final class SizeTiered implements Compaction {
        private final int threshold;
        private final List<List<SSTable>> tiers = new ArrayList<>();   // tier 0 = menores e mais novas

        public SizeTiered(int threshold) {
            this.threshold = threshold;
        }

        public void onFlush(SSTable t, LsmTree tree) {
            tier(0).add(0, t);
            for (int i = 0; i < tiers.size(); i++) {
                if (tier(i).size() >= threshold) {
                    List<SSTable> inputs = new ArrayList<>(tier(i));
                    tier(i).clear();
                    Set<SSTable> merging = new HashSet<>(inputs);
                    List<SSTable> older = all().stream().filter(o -> !merging.contains(o)).toList();
                    // um tombstone só pode sumir se nenhuma tabela fora do merge ainda tiver a chave
                    List<Entry> merged = MergingIterator.mergeAll(inputs,
                            e -> older.stream().noneMatch(o -> o.coversKey(e.key()) && o.mightContain(e.key())));
                    tree.countCompaction();
                    if (!merged.isEmpty()) tier(i + 1).add(0, tree.writeCompacted(merged, i + 1));
                }
            }
        }

        private List<SSTable> tier(int i) {
            while (tiers.size() <= i) tiers.add(new ArrayList<>());
            return tiers.get(i);
        }

        public List<SSTable> readOrder(String key) {
            return all().stream().filter(t -> t.coversKey(key)).toList();
        }

        public List<SSTable> all() {
            List<SSTable> out = new ArrayList<>();
            for (List<SSTable> tier : tiers) out.addAll(tier);   // tier menor = dados mais novos
            return out;
        }

        public void compactAll(LsmTree tree) {
            List<SSTable> everything = all();
            List<Entry> merged = MergingIterator.mergeAll(everything, e -> true);
            tiers.clear();
            if (!merged.isEmpty()) tier(0).add(tree.writeCompacted(merged, 0));
        }

        public String name() {
            return "size-tiered";
        }

        public String shape() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < tiers.size(); i++) if (!tiers.get(i).isEmpty()) sb.append("T").append(i).append(":").append(tiers.get(i).size()).append(" ");
            return sb.toString().trim();
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Leveled (padrão do LevelDB e do RocksDB; LCS no Cassandra).
     *  - L0: tabelas vindas do flush, que podem se sobrepor. Com {@code l0Trigger} delas, todas descem para L1.
     *  - L1, L2, ...: cada nível é UMA sequência ordenada, partida em tabelas pequenas que não se sobrepõem.
     *    O nível n cabe {@code fanout}^n vezes o tamanho de uma tabela. Passou disso, uma tabela do nível
     *    desce e é juntada só com as tabelas do nível de baixo que se sobrepõem a ela.
     *
     * Uma chave está em no máximo uma tabela por nível: LEITURA e ESPAÇO baixos. Em troca, cada vez que
     * uma tabela desce, ela reescreve ~fanout tabelas do nível de baixo: amplificação de ESCRITA alta.
     */
    final class Leveled implements Compaction {
        private final int l0Trigger;
        private final int fanout;
        private final int tableEntries;
        private final List<SSTable> l0 = new ArrayList<>();                  // mais nova primeiro
        private final List<List<SSTable>> levels = new ArrayList<>();        // levels[0] = L1, ordenado por minKey
        private final List<String> cursors = new ArrayList<>();              // round-robin de qual tabela desce

        public Leveled(int l0Trigger, int fanout, int tableEntries) {
            this.l0Trigger = l0Trigger;
            this.fanout = fanout;
            this.tableEntries = tableEntries;
        }

        public void onFlush(SSTable t, LsmTree tree) {
            l0.add(0, t);
            if (l0.size() >= l0Trigger) {
                List<SSTable> inputs = new ArrayList<>(l0);
                String lo = inputs.stream().map(SSTable::minKey).min(String::compareTo).orElseThrow();
                String hi = inputs.stream().map(SSTable::maxKey).max(String::compareTo).orElseThrow();
                List<SSTable> overlap = level(1).stream().filter(x -> x.overlaps(lo, hi)).toList();
                inputs.addAll(overlap);
                l0.clear();
                pushDown(inputs, overlap, 1, tree);
            }
            for (int n = 1; n <= levels.size(); n++) {
                while (entries(n) > capacity(n)) {
                    SSTable victim = pickVictim(n);
                    List<SSTable> overlap = level(n + 1).stream().filter(x -> x.overlaps(victim.minKey(), victim.maxKey())).toList();
                    level(n).remove(victim);
                    List<SSTable> inputs = new ArrayList<>();
                    inputs.add(victim);
                    inputs.addAll(overlap);
                    pushDown(inputs, overlap, n + 1, tree);
                }
            }
        }

        /** Junta {@code inputs}, tira {@code replaced} do nível {@code target} e grava o resultado lá, em tabelas pequenas. */
        private void pushDown(List<SSTable> inputs, List<SSTable> replaced, int target, LsmTree tree) {
            level(target).removeAll(replaced);
            List<Entry> merged = MergingIterator.mergeAll(inputs, e -> noDeeperCopy(e.key(), target));
            tree.countCompaction();
            for (int i = 0; i < merged.size(); i += tableEntries) {
                level(target).add(tree.writeCompacted(merged.subList(i, Math.min(merged.size(), i + tableEntries)), target));
            }
            level(target).sort(Comparator.comparing(SSTable::minKey));
        }

        /** Tombstone pode sumir se nenhum nível mais fundo tiver versão antiga da chave. */
        private boolean noDeeperCopy(String key, int target) {
            for (int n = target + 1; n <= levels.size(); n++) {
                SSTable t = find(n, key);
                if (t != null && t.mightContain(key)) return false;
            }
            return true;
        }

        private SSTable pickVictim(int n) {
            while (cursors.size() < n) cursors.add("");
            String cursor = cursors.get(n - 1);
            SSTable pick = level(n).stream().filter(t -> t.minKey().compareTo(cursor) > 0).findFirst().orElse(level(n).get(0));
            cursors.set(n - 1, pick.maxKey());
            return pick;
        }

        private List<SSTable> level(int n) {
            while (levels.size() < n) levels.add(new ArrayList<>());
            return levels.get(n - 1);
        }

        private long entries(int n) {
            return level(n).stream().mapToLong(SSTable::size).sum();
        }

        private long capacity(int n) {
            return (long) Math.pow(fanout, n) * tableEntries;
        }

        /** No nível n (>= 1) as tabelas não se sobrepõem: busca binária acha a única candidata. */
        private SSTable find(int n, String key) {
            List<SSTable> lv = level(n);
            int lo = 0, hi = lv.size() - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                SSTable t = lv.get(mid);
                if (key.compareTo(t.minKey()) < 0) hi = mid - 1;
                else if (key.compareTo(t.maxKey()) > 0) lo = mid + 1;
                else return t;
            }
            return null;
        }

        public List<SSTable> readOrder(String key) {
            List<SSTable> out = new ArrayList<>(l0.stream().filter(t -> t.coversKey(key)).toList());
            for (int n = 1; n <= levels.size(); n++) {
                SSTable t = find(n, key);
                if (t != null) out.add(t);
            }
            return out;
        }

        public List<SSTable> all() {
            List<SSTable> out = new ArrayList<>(l0);
            for (List<SSTable> lv : levels) out.addAll(lv);
            return out;
        }

        public void compactAll(LsmTree tree) {
            List<Entry> merged = MergingIterator.mergeAll(all(), e -> true);
            int bottom = Math.max(1, levels.size());
            l0.clear();
            levels.clear();
            tree.countCompaction();
            for (int i = 0; i < merged.size(); i += tableEntries) {
                level(bottom).add(tree.writeCompacted(merged.subList(i, Math.min(merged.size(), i + tableEntries)), bottom));
            }
        }

        public String name() {
            return "leveled";
        }

        public String shape() {
            StringBuilder sb = new StringBuilder("L0:" + l0.size());
            for (int n = 1; n <= levels.size(); n++) sb.append(" L").append(n).append(":").append(level(n).size());
            return sb.toString();
        }
    }
}
