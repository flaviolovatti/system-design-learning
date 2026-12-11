package systemdesign.dataprocessing.lakehouse;

import java.util.HashMap;
import java.util.Map;

/**
 * O catálogo: a única coisa mutável da tabela. Guarda, para cada tabela, o caminho dos metadados atuais.
 * O commit é um compare-and-swap nesse ponteiro: "troque de A para B, mas só se ainda for A".
 * Na prática é o Hive Metastore, o AWS Glue, um catálogo REST, Nessie, ou o próprio log do Delta Lake.
 */
final class Catalog {

    private final Map<String, String> pointers = new HashMap<>();
    long casOk, casFailed;

    String current(String table) {
        return pointers.get(table);
    }

    void create(String table, String metadataPath) {
        if (pointers.putIfAbsent(table, metadataPath) != null) throw new IllegalStateException("tabela já existe");
    }

    synchronized boolean compareAndSwap(String table, String expected, String next) {
        if (!expected.equals(pointers.get(table))) {
            casFailed++;
            return false;
        }
        pointers.put(table, next);
        casOk++;
        return true;
    }
}
