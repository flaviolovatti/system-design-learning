package systemdesign.storage.btree;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Buffer pool: as páginas do disco que estão na memória, com despejo LRU.
 *
 *  - Ler uma página que não está no pool = 1 leitura de disco (miss). Como toda busca passa pela raiz
 *    e pelos nós internos, eles ficam sempre "quentes": na prática, só a folha costuma vir do disco.
 *  - Mudar uma página a deixa SUJA na memória. Ela não é gravada a cada mudança: o WAL já garante a
 *    durabilidade. Páginas sujas vão para o disco quando são despejadas ou no CHECKPOINT. Várias
 *    mudanças na mesma página antes do checkpoint viram uma gravação só.
 *  - {@code writeThrough} simula o jeito ingênuo: gravar a página inteira a cada mudança.
 *  - {@code fullPageWrites} simula o Postgres: na primeira mudança de uma página depois de um
 *    checkpoint, a página inteira vai para o WAL (proteção contra página gravada pela metade).
 */
final class BufferPool {

    private final int capacity;
    private final int pageBytes;
    private final Map<Integer, Boolean> lru = new LinkedHashMap<>(16, 0.75f, true);   // id → suja?
    private final Set<Integer> loggedSinceCheckpoint = new HashSet<>();
    boolean writeThrough;
    boolean fullPageWrites;
    long pageReads, pageWrites, walBytes, checkpoints;

    BufferPool(int capacityPages, int pageBytes) {
        this.capacity = capacityPages;
        this.pageBytes = pageBytes;
    }

    /** A página foi lida (busca, inserção, scan). */
    void read(int pageId) {
        if (lru.containsKey(pageId)) {
            lru.get(pageId);                 // atualiza a ordem LRU
            return;
        }
        pageReads++;
        admit(pageId, false);
    }

    /** A página foi modificada em memória. {@code walRecordBytes}: tamanho do registro de log da mudança. */
    void modify(int pageId, int walRecordBytes) {
        walBytes += walRecordBytes;
        if (fullPageWrites && loggedSinceCheckpoint.add(pageId)) walBytes += pageBytes;
        if (writeThrough) {
            pageWrites++;
            if (!lru.containsKey(pageId)) admit(pageId, false);
            return;
        }
        if (lru.containsKey(pageId)) lru.put(pageId, true);
        else admit(pageId, true);
    }

    /** Página nova criada por um split: já nasce na memória (não é lida do disco). */
    void created(int pageId) {
        if (writeThrough) pageWrites++;
        admit(pageId, !writeThrough);
    }

    private void admit(int pageId, boolean dirty) {
        lru.put(pageId, dirty);
        if (lru.size() > capacity) {
            Map.Entry<Integer, Boolean> eldest = lru.entrySet().iterator().next();
            if (eldest.getValue()) pageWrites++;   // despejar uma página suja obriga a gravá-la
            lru.remove(eldest.getKey());
        }
    }

    /** Grava todas as páginas sujas. Depois disso, o WAL antigo pode ser descartado. */
    void checkpoint() {
        checkpoints++;
        for (Map.Entry<Integer, Boolean> e : lru.entrySet()) {
            if (e.getValue()) {
                pageWrites++;
                e.setValue(false);
            }
        }
        loggedSinceCheckpoint.clear();
    }

    void resetCounters() {
        pageReads = pageWrites = walBytes = checkpoints = 0;
    }

    void clear() {
        lru.clear();
        loggedSinceCheckpoint.clear();
    }

    int pageBytes() {
        return pageBytes;
    }
}
