package systemdesign.casestudies.filesync;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Servidor de metadados: a árvore de arquivos e um journal de mudanças.
 *
 *  - Cada arquivo tem um id estável, um caminho e uma versão; o conteúdo é a lista de hashes dos chunks.
 *  - Toda mudança vai para o journal com um número de sequência crescente. O cliente guarda o último
 *    número que viu (o cursor) e pergunta "o que mudou depois do cursor X?": recebe só as mudanças,
 *    não a lista inteira. É o mesmo desenho do CDC (exemplo 38) e do log particionado (22).
 *  - Commit condicional: o cliente diz em qual versão se baseou. Se o arquivo já está em outra versão,
 *    o servidor recusa e o cliente trata o conflito (exemplos 21 e 26). Sem isso, o último a chegar
 *    apaga a edição do outro sem ninguém perceber.
 */
final class MetadataServer {

    record Entry(long id, String path, int version, List<String> chunks, boolean deleted) {
    }

    record Change(long seq, long id, String path, int version, boolean deleted) {
    }

    enum Result { OK, CONFLICT }

    final Map<Long, Entry> files = new HashMap<>();
    final List<Change> journal = new ArrayList<>();
    private long nextId = 1;
    boolean checkBaseVersion = true;
    long requests;

    long create(String path, List<String> chunks) {
        long id = nextId++;
        put(new Entry(id, path, 1, chunks, false));
        return id;
    }

    /** Grava uma nova versão se o cliente partiu da versão atual (ou se a checagem estiver desligada). */
    Result commit(long id, int baseVersion, String path, List<String> chunks) {
        requests++;
        Entry cur = files.get(id);
        if (checkBaseVersion && cur.version() != baseVersion) return Result.CONFLICT;
        put(new Entry(id, path, cur.version() + 1, chunks, false));
        return Result.OK;
    }

    private void put(Entry e) {
        files.put(e.id(), e);
        journal.add(new Change(journal.size() + 1, e.id(), e.path(), e.version(), e.deleted()));
    }

    /** Mudanças depois do cursor. */
    List<Change> changesSince(long cursor) {
        requests++;
        return journal.subList((int) Math.min(cursor, journal.size()), journal.size());
    }

    long cursor() {
        return journal.size();
    }

    Entry byPath(String path) {
        for (Entry e : files.values()) if (e.path().equals(path) && !e.deleted()) return e;
        return null;
    }
}
