package systemdesign.storage.lsmtree;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * Merge k-way de várias fontes ordenadas (memtable e SSTables), devolvendo cada chave UMA vez,
 * na versão mais nova (maior seq).
 *
 * É o coração da LSM tree: a compaction usa para juntar tabelas, e o scan usa para ler um
 * intervalo que está espalhado por várias tabelas. Um heap com a "cabeça" de cada fonte dá a
 * menor chave em O(log k); as versões mais velhas da mesma chave são descartadas (shadowed).
 *
 * Tombstones NÃO são removidos aqui: quem chama decide (o scan os pula; a compaction só pode
 * descartá-los quando nenhuma tabela mais antiga ainda tem a chave).
 */
final class MergingIterator implements Iterator<Entry> {

    private record Head(Entry entry, Iterator<Entry> source) {
    }

    private final PriorityQueue<Head> heap = new PriorityQueue<>(
            Comparator.comparing((Head h) -> h.entry().key()).thenComparing(h -> -h.entry().seq()));
    private long entriesRead;
    private long shadowed;

    MergingIterator(List<Iterator<Entry>> sources) {
        for (Iterator<Entry> s : sources) advance(s);
    }

    private void advance(Iterator<Entry> s) {
        if (s.hasNext()) {
            heap.add(new Head(s.next(), s));
            entriesRead++;
        }
    }

    @Override
    public boolean hasNext() {
        return !heap.isEmpty();
    }

    @Override
    public Entry next() {
        if (heap.isEmpty()) throw new NoSuchElementException();
        Head top = heap.poll();
        advance(top.source());
        while (!heap.isEmpty() && heap.peek().entry().key().equals(top.entry().key())) {
            Head older = heap.poll();      // mesma chave, seq menor: versão velha, descartada
            shadowed++;
            advance(older.source());
        }
        return top.entry();
    }

    /** Entradas tiradas das fontes (inclui versões velhas e tombstones). */
    long entriesRead() {
        return entriesRead;
    }

    long shadowed() {
        return shadowed;
    }

    static List<Entry> mergeAll(List<SSTable> tables, java.util.function.Predicate<Entry> dropTombstone) {
        List<Iterator<Entry>> its = new ArrayList<>();
        for (SSTable t : tables) its.add(t.iterator());
        MergingIterator it = new MergingIterator(its);
        List<Entry> out = new ArrayList<>();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.isTombstone() && dropTombstone.test(e)) continue;
            out.add(e);
        }
        return out;
    }
}
