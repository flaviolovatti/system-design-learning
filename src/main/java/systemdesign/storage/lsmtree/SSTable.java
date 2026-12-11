package systemdesign.storage.lsmtree;

import systemdesign.storage.bloomfilter.BloomFilter;

import java.util.Iterator;
import java.util.List;

/**
 * SSTable (Sorted String Table): um arquivo IMUTÁVEL com entradas ordenadas por chave.
 *
 * Layout de uma SSTable real (LevelDB, RocksDB, Cassandra):
 *   [bloco 0][bloco 1]...[bloco n][índice esparso][bloom filter][rodapé]
 *  - blocos de dados (~4 KB): aqui, 16 entradas cada;
 *  - índice esparso: a primeira chave de cada bloco. Fica na memória; uma busca binária nele diz
 *    qual bloco pode ter a chave, e só esse bloco é lido do disco;
 *  - Bloom filter (exemplo 17): diz "não está" sem ler bloco nenhum;
 *  - menor e maior chave: se a chave está fora do intervalo, nem o filtro é consultado.
 *
 * Imutável: nunca é editada. Atualizações e deletes vão para tabelas novas; a compaction junta
 * tabelas velhas numa nova e apaga as antigas.
 */
public final class SSTable {

    static final int BLOCK_ENTRIES = 16;

    final int id;
    final int level;
    private final List<Entry> entries;
    private final String[] blockFirstKeys;
    private final BloomFilter bloom;
    private final long sizeBytes;

    SSTable(int id, List<Entry> sortedEntries, int level) {
        this.id = id;
        this.level = level;
        this.entries = List.copyOf(sortedEntries);
        int blocks = (entries.size() + BLOCK_ENTRIES - 1) / BLOCK_ENTRIES;
        this.blockFirstKeys = new String[blocks];
        for (int b = 0; b < blocks; b++) blockFirstKeys[b] = entries.get(b * BLOCK_ENTRIES).key();
        this.bloom = BloomFilter.forCapacity(Math.max(1, entries.size()), 0.01);
        long size = 0;
        for (Entry e : entries) {
            bloom.add(e.key());
            size += e.sizeBytes();
        }
        this.sizeBytes = size;
    }

    public String minKey() {
        return entries.get(0).key();
    }

    public String maxKey() {
        return entries.get(entries.size() - 1).key();
    }

    boolean coversKey(String key) {
        return key.compareTo(minKey()) >= 0 && key.compareTo(maxKey()) <= 0;
    }

    boolean overlaps(String lo, String hi) {
        return maxKey().compareTo(lo) >= 0 && minKey().compareTo(hi) <= 0;
    }

    boolean mightContain(String key) {
        return bloom.mightContain(key);
    }

    /** Busca binária no índice esparso (memória) e leitura de UM bloco (disco). */
    Entry readFromDisk(String key) {
        int block = blockFor(key);
        int from = block * BLOCK_ENTRIES, to = Math.min(entries.size(), from + BLOCK_ENTRIES);
        for (int i = from; i < to; i++) {
            if (entries.get(i).key().equals(key)) return entries.get(i);
        }
        return null;
    }

    int blockFor(String key) {
        int lo = 0, hi = blockFirstKeys.length - 1, ans = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (blockFirstKeys[mid].compareTo(key) <= 0) { ans = mid; lo = mid + 1; } else hi = mid - 1;
        }
        return ans;
    }

    /** Iterador a partir da primeira chave >= {@code from}, para scans e merges. */
    Iterator<Entry> iteratorFrom(String from) {
        int lo = 0, hi = entries.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (entries.get(mid).key().compareTo(from) < 0) lo = mid + 1; else hi = mid;
        }
        return entries.subList(lo, entries.size()).iterator();
    }

    Iterator<Entry> iterator() {
        return entries.iterator();
    }

    List<Entry> entries() {
        return entries;
    }

    String[] sparseIndex() {
        return blockFirstKeys.clone();
    }

    long bloomBytes() {
        return bloom.sizeInBytes();
    }

    long sizeBytes() {
        return sizeBytes;
    }

    int size() {
        return entries.size();
    }

    long tombstones() {
        return entries.stream().filter(Entry::isTombstone).count();
    }

    @Override
    public String toString() {
        return "SST-" + id;
    }
}
