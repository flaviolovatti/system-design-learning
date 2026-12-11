package systemdesign.dataprocessing.lakehouse;

import systemdesign.dataprocessing.lakehouse.Model.DataFile;
import systemdesign.dataprocessing.lakehouse.Model.Row;

import java.util.ArrayList;
import java.util.List;

/**
 * O data lake "cru": a tabela é só um prefixo ("diretório") de arquivos. O que estiver lá é a tabela.
 *
 *  - Ler = LIST do prefixo + abrir cada arquivo. Um escritor no meio de um lote de 10 arquivos deixa o
 *    leitor ver 3, 7, 9 deles: um resultado que nunca existiu.
 *  - Reescrever uma partição = listar, ler, gravar o arquivo novo e apagar "tudo o que está no diretório".
 *    O que outro escritor colocou ali no meio do caminho é apagado junto, sem ninguém perceber.
 */
final class RawLake {

    final ObjectStore store;
    final String prefix;
    private int seq;

    RawLake(ObjectStore store, String prefix) {
        this.store = store;
        this.prefix = prefix;
    }

    String put(int day, List<Row> rows) {
        DataFile f = DataFile.of(String.format("%sday=%03d/part-%06d.parquet", prefix, day, ++seq), day, rows);
        store.put(f.path(), f, f.size());
        return f.path();
    }

    long count(String partPrefix) {
        long n = 0;
        for (String k : store.list(partPrefix)) n += ((DataFile) store.get(k)).rows().size();
        return n;
    }

    /** Passo a passo, para a demo intercalar com outro escritor: lista, lê, grava o junto, apaga. */
    final class Rewrite {
        final String part;
        List<String> listed;
        List<Row> rows = new ArrayList<>();
        String output;

        Rewrite(String part) {
            this.part = part;
        }

        void listAndRead() {
            listed = store.list(part);
            for (String k : listed) rows.addAll(((DataFile) store.get(k)).rows());
        }

        void writeCompacted(int day) {
            output = put(day, rows);
        }

        /** Como um "rm -r" seguido de "mv": apaga tudo que está no diretório agora, menos o arquivo novo. */
        void deleteEverythingElse() {
            for (String k : store.list(part)) if (!k.equals(output)) store.delete(k);
        }
    }
}
