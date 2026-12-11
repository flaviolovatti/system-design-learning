package systemdesign.storage.objectstorage;

import java.util.HashSet;
import java.util.Set;

/**
 * Coleta de lixo de chunks órfãos por mark-and-sweep.
 *
 *  - MARK: tudo o que algum metadado referencia (versões de objetos e partes de uploads multipart
 *    ainda abertos) está vivo.
 *  - SWEEP: o resto é lixo, MAS só é apagado se for mais velho que uma carência.
 *
 * A carência existe porque um PUT em andamento já gravou chunks e ainda não gravou o metadado:
 * olhando só os metadados, esses chunks parecem órfãos. Apagá-los corromperia o objeto no momento
 * do commit. Com carência maior que a duração máxima de um upload, isso não acontece.
 *
 * Diferente da contagem de referências, o mark-and-sweep não depende de nenhuma operação ter
 * terminado direito: chunks largados por um processo que caiu no meio são achados na próxima rodada.
 */
final class GarbageCollector {

    record Result(int marked, int swept, int keptByGrace) {
    }

    private GarbageCollector() {
    }

    static Result markAndSweep(ObjectStore s, long graceTicks) {
        Set<String> live = new HashSet<>(s.meta.referencedChunks());
        for (ObjectStore.Multipart m : s.uploads.values()) for (ObjectStore.Part p : m.parts.values()) live.addAll(p.chunks());
        int swept = 0, kept = 0;
        for (String id : s.chunks.ids()) {
            if (live.contains(id)) continue;
            if (s.now - s.chunks.writtenAt(id) < graceTicks) {
                kept++;
                continue;
            }
            s.chunks.delete(id);
            swept++;
        }
        return new Result(live.size(), swept, kept);
    }

    /** Chunks que existem nos nós de dados e que nenhum metadado referencia. */
    static int orphans(ObjectStore s) {
        Set<String> live = new HashSet<>(s.meta.referencedChunks());
        for (ObjectStore.Multipart m : s.uploads.values()) for (ObjectStore.Part p : m.parts.values()) live.addAll(p.chunks());
        int n = 0;
        for (String id : s.chunks.ids()) if (!live.contains(id)) n++;
        return n;
    }
}
