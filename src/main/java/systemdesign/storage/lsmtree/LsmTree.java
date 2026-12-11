package systemdesign.storage.lsmtree;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.TreeMap;

/**
 * LSM tree (Log-Structured Merge tree): o motor de armazenamento de Cassandra, RocksDB, LevelDB,
 * HBase, ScyllaDB e do armazenamento do Bigtable.
 *
 * ESCRITA (sempre sequencial, nunca edita no lugar):
 *   1. anexa no WAL (para sobreviver a crash);
 *   2. grava na MEMTABLE, uma árvore ordenada na memória;
 *   3. memtable cheia → FLUSH: vira uma SSTable imutável no disco, e o WAL recomeça.
 *
 * LEITURA (da fonte mais nova para a mais antiga; a primeira que tiver a chave ganha):
 *   memtable → SSTables na ordem da compaction. Em cada tabela: intervalo de chaves (memória) →
 *   Bloom filter (memória) → índice esparso (memória) → UM bloco lido do disco.
 *
 * COMPACTION: junta tabelas em segundo plano para limitar quantas a leitura precisa olhar e para
 * descartar versões velhas e tombstones. Ver {@link Compaction}.
 */
public class LsmTree {

    /** O que aconteceu numa leitura, passo a passo. */
    public record Lookup(Entry entry, List<String> steps, int blockReads) {
        public String value() {
            return entry == null || entry.isTombstone() ? null : entry.value();
        }
    }

    /** Resultado de um scan e o quanto ele custou. */
    /** {@code tablesTouched}: SSTables cujo intervalo cruza o trecho que o scan percorreu (as que ele precisou ler). */
    public record Scan(List<Entry> rows, long entriesRead, long tombstonesSkipped, int tablesTouched) {
    }

    private final int memtableMaxEntries;
    private final Compaction compaction;
    private final boolean useBloom;
    private final WriteAheadLog wal;
    private final DiskStats stats;
    private TreeMap<String, Entry> memtable = new TreeMap<>();
    private long seq;
    private int nextTableId = 1;

    public LsmTree(int memtableMaxEntries, Compaction compaction, boolean useBloom, WriteAheadLog wal, DiskStats stats) {
        this.memtableMaxEntries = memtableMaxEntries;
        this.compaction = compaction;
        this.useBloom = useBloom;
        this.wal = wal;
        this.stats = stats;
    }

    public static LsmTree inMemory(int memtableMaxEntries, Compaction compaction) {
        return new LsmTree(memtableMaxEntries, compaction, true, null, new DiskStats());
    }

    // ---------- escrita ----------

    public void put(String key, String value) {
        write(new Entry(key, value, ++seq));
    }

    /** Delete = escrever um tombstone. Nada é apagado agora. */
    public void delete(String key) {
        write(new Entry(key, null, ++seq));
    }

    private void write(Entry e) {
        stats.userBytes += e.sizeBytes();
        if (wal != null) wal.append(e);        // 1. log primeiro
        memtable.put(e.key(), e);              // 2. depois a memória
        if (memtable.size() >= memtableMaxEntries) flush();
    }

    /** Memtable → SSTable no disco (escrita sequencial de um arquivo inteiro). */
    public SSTable flush() {
        if (memtable.isEmpty()) return null;
        SSTable t = new SSTable(nextTableId++, new ArrayList<>(memtable.values()), 0);
        stats.flushBytes += t.sizeBytes();
        memtable = new TreeMap<>();
        if (wal != null) wal.truncate();
        compaction.onFlush(t, this);
        return t;
    }

    /** Usado pelas estratégias de compaction: grava uma tabela nova e conta os bytes reescritos. */
    SSTable writeCompacted(List<Entry> sorted, int level) {
        SSTable t = new SSTable(nextTableId++, sorted, level);
        stats.compactionBytes += t.sizeBytes();
        return t;
    }

    void countCompaction() {
        stats.compactions++;
    }

    public void compactAll() {
        compaction.compactAll(this);
    }

    // ---------- leitura ----------

    public String get(String key) {
        return lookup(key, false).value();
    }

    public Lookup lookup(String key, boolean trace) {
        stats.gets++;
        List<String> steps = trace ? new ArrayList<>() : null;
        Entry inMem = memtable.get(key);
        if (inMem != null) {
            if (trace) steps.add("memtable: achou " + show(inMem));
            return new Lookup(inMem, steps, 0);
        }
        if (trace) steps.add("memtable: não tem");
        int reads = 0;
        for (SSTable t : compaction.readOrder(key)) {
            stats.tablesChecked++;
            if (useBloom && !t.mightContain(key)) {
                stats.bloomSkips++;
                if (trace) steps.add(t + ": bloom diz NÃO → pula, sem ler disco");
                continue;
            }
            reads++;
            stats.blockReads++;
            Entry e = t.readFromDisk(key);
            if (e == null) {
                if (trace) steps.add(t + ": " + (useBloom ? "bloom diz TALVEZ" : "sem bloom") + " → lê bloco " + t.blockFor(key) + " → não está (leitura à toa)");
                continue;
            }
            if (trace) steps.add(t + ": bloom diz TALVEZ → lê bloco " + t.blockFor(key) + " → achou " + show(e));
            return new Lookup(e, steps, reads);
        }
        if (trace && compaction.all().stream().noneMatch(t -> t.coversKey(key))) steps.add("nenhuma SSTable cobre essa chave (fora de min..max)");
        return new Lookup(null, steps, reads);
    }

    /** Lê até {@code limit} chaves vivas a partir de {@code from}, juntando memtable e todas as tabelas que se sobrepõem. */
    public Scan scan(String from, int limit) {
        List<Iterator<Entry>> sources = new ArrayList<>();
        sources.add(memtable.tailMap(from, true).values().iterator());
        for (SSTable t : compaction.all()) {
            if (t.maxKey().compareTo(from) >= 0) sources.add(t.iteratorFrom(from));
        }
        MergingIterator it = new MergingIterator(sources);
        List<Entry> rows = new ArrayList<>();
        long tombstones = 0;
        String last = from;
        while (it.hasNext() && rows.size() < limit) {
            Entry e = it.next();
            last = e.key();
            if (e.isTombstone()) tombstones++;
            else rows.add(e);
        }
        String end = last;
        int touched = (int) compaction.all().stream().filter(t -> t.overlaps(from, end)).count();
        return new Scan(rows, it.entriesRead(), tombstones, touched);
    }

    // ---------- crash ----------

    /** O processo morre: a memtable (memória) some; do WAL, só sobra o que passou por fsync. */
    public void crash() {
        memtable = new TreeMap<>();
        if (wal != null) wal.crash();
    }

    /** Na volta, reaplica o WAL na memtable. Devolve quantas escritas foram recuperadas. */
    public int recover() {
        if (wal == null) return 0;
        List<Entry> log = wal.replay();
        for (Entry e : log) {
            memtable.put(e.key(), e);
            seq = Math.max(seq, e.seq());
        }
        return log.size();
    }

    // ---------- métricas ----------

    public long diskBytes() {
        return compaction.all().stream().mapToLong(SSTable::sizeBytes).sum();
    }

    /** Bytes das versões vivas (o que sobraria depois de uma compaction completa). */
    public long liveBytes() {
        List<Iterator<Entry>> sources = new ArrayList<>();
        sources.add(memtable.values().iterator());
        for (SSTable t : compaction.all()) sources.add(t.iterator());
        MergingIterator it = new MergingIterator(sources);
        long live = 0;
        while (it.hasNext()) {
            Entry e = it.next();
            if (!e.isTombstone()) live += e.sizeBytes();
        }
        return live;
    }

    public double spaceAmplification() {
        long live = liveBytes();
        return live == 0 ? 0 : (double) diskBytes() / live;
    }

    public long tombstonesOnDisk() {
        return compaction.all().stream().mapToLong(SSTable::tombstones).sum();
    }

    public List<SSTable> tables() {
        return compaction.all();
    }

    public int memtableSize() {
        return memtable.size();
    }

    public List<Entry> memtableEntries() {
        return List.copyOf(memtable.values());
    }

    public DiskStats stats() {
        return stats;
    }

    public Compaction compaction() {
        return compaction;
    }

    private static String show(Entry e) {
        return e.isTombstone() ? "TOMBSTONE (seq " + e.seq() + ") → apagada, para aqui" : e.value() + " (seq " + e.seq() + ")";
    }
}
