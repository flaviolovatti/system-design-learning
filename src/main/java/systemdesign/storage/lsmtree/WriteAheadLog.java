package systemdesign.storage.lsmtree;

import java.util.ArrayList;
import java.util.List;

/**
 * Write-ahead log: toda escrita é anexada aqui ANTES de ir para a memtable.
 *
 * A memtable vive na memória e some num crash. O WAL é um arquivo só de append (escrita sequencial,
 * barata) que permite reconstruí-la. Depois do flush, os dados já estão numa SSTable e o log pode
 * ser descartado.
 *
 * O detalhe que importa é o fsync. Um write() comum para no cache do sistema operacional; só o
 * fsync garante que chegou ao disco. Fazer fsync a cada escrita é seguro e caro; agrupar várias
 * escritas por fsync (group commit) é barato e arrisca perder as do último grupo. Aqui o "cache do
 * SO" é a lista {@code buffer}, e um crash a descarta.
 */
public class WriteAheadLog {

    private final int syncEvery;
    private final DiskStats stats;
    private final List<Entry> durable = new ArrayList<>();
    private final List<Entry> buffer = new ArrayList<>();

    /** @param syncEvery fsync a cada quantas escritas (1 = toda escrita é durável ao retornar) */
    public WriteAheadLog(int syncEvery, DiskStats stats) {
        this.syncEvery = syncEvery;
        this.stats = stats;
    }

    public void append(Entry e) {
        buffer.add(e);
        stats.walBytes += e.sizeBytes();
        if (buffer.size() >= syncEvery) sync();
    }

    public void sync() {
        if (buffer.isEmpty()) return;
        durable.addAll(buffer);
        buffer.clear();
        stats.fsyncs++;
    }

    /** O processo morre: o que não passou por fsync se perde. */
    void crash() {
        buffer.clear();
    }

    /** Depois do flush, tudo está numa SSTable: o log pode recomeçar vazio. */
    void truncate() {
        durable.clear();
        buffer.clear();
    }

    List<Entry> replay() {
        return List.copyOf(durable);
    }
}
