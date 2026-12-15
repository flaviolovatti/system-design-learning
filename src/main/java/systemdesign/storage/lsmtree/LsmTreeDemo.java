package systemdesign.storage.lsmtree;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Demo da LSM tree em 6 cenários.
 * Acompanhe a saída junto com docs/storage/18-lsm-tree.html.
 */
public class LsmTreeDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        LsmTree small = scenario1_writePath();
        scenario2_readPath(small);
        scenario3_crashRecovery();
        scenario4_withoutCompaction();
        scenario5_compactionStrategies();
        scenario6_tombstones();
    }

    /** Memtable de 4 entradas: cada 4 escritas viram uma SSTable imutável. */
    static LsmTree scenario1_writePath() {
        title("Cenário 1 — Caminho da escrita: WAL → memtable → flush para SSTable");
        DiskStats stats = new DiskStats();
        LsmTree tree = new LsmTree(4, new Compaction.None(), true, new WriteAheadLog(1, stats), stats);
        String[][] batches = {
                {"put user:duda BA", "put user:ana SP", "put user:caio MG", "put user:bia RJ"},
                {"put user:ana PR", "put user:eva RS", "del user:bia", "put user:fabio SC"},
                {"put user:gabi PE", "put user:hugo AM", "put user:ana AC", "put user:ivo GO"},
                {"put user:joao PA", "put user:caio MS"}};
        for (String[] batch : batches) {
            for (String op : batch) {
                String[] p = op.split(" ");
                if (p[0].equals("put")) tree.put(p[1], p[2]); else tree.delete(p[1]);
                String mem = tree.memtableSize() == 0 ? "cheia (4 entradas)" : keys(tree.memtableEntries());
                System.out.printf("  %-18s → WAL (append) → memtable %s%n", op, mem);
            }
            List<SSTable> ts = tree.tables();
            if (tree.memtableSize() == 0 && !ts.isEmpty()) {
                SSTable t = ts.get(0);
                System.out.printf("  memtable cheia → FLUSH → %s, imutável: %s%n", t,
                        t.entries().stream().map(e -> e.key().substring(5) + "=" + (e.isTombstone() ? "✝" : e.value())).collect(Collectors.joining(" ")));
                System.out.printf("      índice esparso %s · bloom %d bytes · chaves %s..%s · WAL zerado%n%n",
                        List.of(t.sparseIndex()), t.bloomBytes(), t.minKey(), t.maxKey());
            }
        }
        System.out.printf("  %d escritas · %d SSTables no disco · %d na memtable%n", 14, tree.tables().size(), tree.memtableSize());
        System.out.println("  » Nenhuma escrita editou nada no lugar: user:ana existe em 3 tabelas, e o delete de user:bia é só mais uma entrada (✝).");
        System.out.println("  » Toda escrita no disco é sequencial: append no WAL ou um arquivo inteiro de uma vez no flush.");
        return tree;
    }

    /** Leitura da mais nova para a mais antiga; a primeira versão encontrada ganha. */
    static void scenario2_readPath(LsmTree tree) {
        title("Cenário 2 — Caminho da leitura: memtable, depois SSTables da mais nova para a mais antiga");
        for (String key : List.of("user:caio", "user:ana", "user:duda", "user:bia", "user:carla", "user:zeca")) {
            LsmTree.Lookup r = tree.lookup(key, true);
            System.out.printf("  get(%s) = %s · %d bloco(s) lido(s)%n", key, r.value() == null ? "não existe" : r.value(), r.blockReads());
            r.steps().forEach(s -> System.out.println("      " + s));
        }
        System.out.println("  » user:caio está na memtable (MS) e numa SSTable (MG): a memtable é mais nova e ganha, sem tocar o disco.");
        System.out.println("  » O tombstone de user:bia para a busca: a versão RJ na SST-1 existe, mas está escondida.");
    }

    /** O WAL devolve o que estava só na memória. O fsync decide quanto se perde. */
    static void scenario3_crashRecovery() {
        title("Cenário 3 — Crash: o que sobra da memtable (1.050 escritas, nenhum flush ainda)");
        System.out.printf("  %-38s %10s %12s %10s%n", "", "fsyncs", "recuperadas", "perdidas");
        for (int syncEvery : new int[]{0, 1, 100}) {
            DiskStats stats = new DiskStats();
            WriteAheadLog wal = syncEvery == 0 ? null : new WriteAheadLog(syncEvery, stats);
            LsmTree tree = new LsmTree(100_000, new Compaction.None(), true, wal, stats);
            for (int i = 0; i < 1050; i++) tree.put(String.format("pedido:%05d", i), "pago");
            tree.crash();
            int recovered = tree.recover();
            String label = syncEvery == 0 ? "sem WAL" : syncEvery == 1 ? "WAL, fsync a cada escrita" : "WAL, fsync a cada 100 (group commit)";
            System.out.printf("  %-38s %10s %12s %10s%n", label, fmt(stats.fsyncs), fmt(recovered), fmt(1050 - recovered));
        }
        System.out.println("  » Sem WAL, tudo que não virou SSTable se perde. Com fsync a cada escrita, nada se perde, ao custo de um fsync por escrita.");
        System.out.println("  » Group commit: 10 fsyncs em vez de 1.050; arrisca as escritas que ainda não chegaram ao próximo fsync (aqui, as 50 últimas).");
        System.out.println("  » Cassandra: commitlog_sync periodic (padrão, 10 s) × batch. RocksDB: WriteOptions.sync. Postgres: synchronous_commit.");
    }

    /** Sem compaction: centenas de tabelas, e cada leitura de chave ausente olha todas. */
    static void scenario4_withoutCompaction() {
        title("Cenário 4 — Sem compaction: 200 mil escritas em 20 mil chaves, memtable de 500");
        System.out.printf("  %-14s %8s %16s %16s %10s%n", "", "tabelas", "blocos/get (há)", "blocos/get (não)", "espaço");
        for (boolean bloom : new boolean[]{false, true}) {
            LsmTree tree = new LsmTree(500, new Compaction.None(), bloom, null, new DiskStats());
            load(tree);
            double[] r = measureReads(tree);
            System.out.printf("  %-14s %8d %16.2f %16.2f %9.1fx%n", bloom ? "com bloom" : "sem bloom", tree.tables().size(), r[0], r[1], tree.spaceAmplification());
        }
        System.out.println("  » Toda tabela cobre o intervalo inteiro de chaves, então o min..max não ajuda: sem bloom, uma chave ausente lê ~356 blocos.");
        System.out.println("  » O bloom resolve a leitura (~360 tabelas × 1% ≈ 3,7 leituras à toa), mas o disco guarda 10 versões de cada chave: 10x de espaço.");
    }

    /** O mesmo trabalho com três estratégias: cada uma escolhe qual amplificação pagar. */
    static void scenario5_compactionStrategies() {
        title("Cenário 5 — Estratégias de compaction (mesma carga do cenário 4)");
        List<Supplier<Compaction>> strategies = List.of(Compaction.None::new, () -> new Compaction.SizeTiered(4), () -> new Compaction.Leveled(4, 10, 500));
        System.out.printf("  %-16s %8s %-20s %8s %8s %12s %10s %10s %10s%n", "", "tabelas", "forma", "escrita", "espaço", "tabelas/get", "blocos há", "blocos não", "scan lê");
        for (Supplier<Compaction> s : strategies) {
            LsmTree tree = new LsmTree(500, s.get(), true, null, new DiskStats());
            load(tree);
            DiskStats st = tree.stats();
            double wa = st.writeAmplification();
            st.resetReads();
            double[] r = measureReads(tree);
            double tablesPerGet = st.tablesCheckedPerGet();
            LsmTree.Scan scan = tree.scan("user:10000", 100);
            System.out.printf("  %-16s %8d %-20s %7.1fx %7.1fx %12.1f %10.2f %10.2f %10d%n", tree.compaction().name(), tree.tables().size(),
                    tree.compaction().shape(), wa, tree.spaceAmplification(), tablesPerGet, r[0], r[1], scan.tablesTouched());
        }
        System.out.println("  escrita = bytes gravados em SSTables ÷ bytes escritos pelo usuário (fora o WAL, que soma +1x em todas)");
        System.out.println("  tabelas/get = bloom filters consultados por get · blocos = lidos do disco por get de chave que existe / não existe\n  scan lê = SSTables que um scan de 100 chaves precisa ler (o intervalo delas cruza o trecho percorrido)");
        System.out.println("  » Size-tiered reescreve menos (escrita baixa), mas guarda mais versões velhas e um scan junta mais tabelas.");
        System.out.println("  » Leveled guarda cada chave em no máximo 1 tabela por nível: espaço e leitura baixos, e paga isso reescrevendo muito.");
    }

    /** Tombstones só somem na compaction. Até lá, um scan passa por cima de todos. */
    static void scenario6_tombstones() {
        title("Cenário 6 — Tombstones: usar a LSM tree como fila");
        LsmTree tree = LsmTree.inMemory(500, new Compaction.Leveled(4, 10, 500));
        for (int i = 0; i < 10_000; i++) tree.put(String.format("fila:%05d", i), "tarefa " + i);
        for (int i = 0; i < 9_990; i++) tree.delete(String.format("fila:%05d", i));   // consumidor apaga o que já processou
        tree.flush();
        LsmTree.Scan before = tree.scan("fila:", 10);
        System.out.printf("  10.000 tarefas enfileiradas, 9.990 consumidas (deletadas). \"Próximas 10 tarefas\":%n");
        System.out.printf("    antes da compaction: %d linhas devolvidas, %s entradas lidas, %s tombstones pulados · %s tombstones em disco%n",
                before.rows().size(), fmt(before.entriesRead()), fmt(before.tombstonesSkipped()), fmt(tree.tombstonesOnDisk()));
        tree.compactAll();
        LsmTree.Scan after = tree.scan("fila:", 10);
        System.out.printf("    depois da compaction completa: %d linhas, %s entradas lidas, %s tombstones · %s tombstones em disco%n",
                after.rows().size(), fmt(after.entriesRead()), fmt(after.tombstonesSkipped()), fmt(tree.tombstonesOnDisk()));
        System.out.println("  » Metade dos tombstones já tinha sumido: os que chegam ao último nível, sem cópia mais antiga abaixo, são descartados na compaction normal.");
        System.out.println("  » Delete é uma escrita. Um padrão de fila (inserir no fim, apagar do começo) faz cada leitura pular milhares de tombstones.");
        System.out.println("  » No Cassandra, isso estoura tombstone_failure_threshold (100 mil) e a consulta falha.");
        System.out.println("  » E não dá para descartar tombstones cedo demais: uma réplica que estava fora poderia \"ressuscitar\" o dado (gc_grace_seconds).");
    }

    // ---------- helpers ----------

    static final int KEYS = 20_000, WRITES = 200_000;

    /** Escritas uniformes: cada chave é atualizada ~10 vezes; valores de 100 caracteres. */
    static void load(LsmTree tree) {
        Random rnd = new Random(7);
        for (int i = 0; i < WRITES; i++) {
            int k = i < KEYS ? i : rnd.nextInt(KEYS);   // primeiro cria todas, depois atualiza
            tree.put(String.format("user:%05d", k), String.format("%-100s", "perfil " + k + " versão " + i));
        }
        tree.flush();
    }

    /** Média de blocos lidos por get: [chaves que existem, chaves que não existem (dentro do intervalo)]. */
    static double[] measureReads(LsmTree tree) {
        Random rnd = new Random(99);
        int n = 5_000;
        long before = tree.stats().blockReads;
        for (int i = 0; i < n; i++) tree.get(String.format("user:%05d", rnd.nextInt(KEYS)));
        long mid = tree.stats().blockReads;
        for (int i = 0; i < n; i++) tree.get(String.format("user:%05d-x", rnd.nextInt(KEYS)));
        long after = tree.stats().blockReads;
        return new double[]{(double) (mid - before) / n, (double) (after - mid) / n};
    }

    static String keys(List<Entry> entries) {
        List<String> out = new ArrayList<>();
        for (Entry e : entries) out.add(e.key().substring(5) + (e.isTombstone() ? "✝" : ""));
        return out.toString();
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
