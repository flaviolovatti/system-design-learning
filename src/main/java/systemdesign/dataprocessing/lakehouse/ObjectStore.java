package systemdesign.dataprocessing.lakehouse;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Object store simulado (como o do exemplo 58): objetos imutáveis por chave, sem diretórios de verdade.
 *
 *  - PUT cria um objeto inteiro de uma vez; não existe "anexar" nem "renomear atômico de diretório".
 *  - LIST por prefixo é paginado (1.000 chaves por página): listar um "diretório" grande custa muitas requisições.
 *  - Não há transação entre objetos: gravar 10 arquivos são 10 PUTs independentes, e um leitor pode ver
 *    só uma parte deles. É esse buraco que o formato de tabela fecha.
 *
 * O relógio é lógico (ms) e só serve para a carência da coleta de lixo.
 */
final class ObjectStore {

    static final int LIST_PAGE = 1000;

    private record Obj(Object value, long size, long createdAt) {
    }

    private final TreeMap<String, Obj> objects = new TreeMap<>();
    long now;
    long puts, gets, deletes, listRequests, bytesWritten, bytesRead;

    void put(String key, Object value, long size) {
        if (objects.containsKey(key)) throw new IllegalStateException("objeto já existe: " + key);
        objects.put(key, new Obj(value, size, now));
        puts++;
        bytesWritten += size;
    }

    Object get(String key) {
        Obj o = objects.get(key);
        if (o == null) throw new IllegalStateException("não existe: " + key);
        gets++;
        bytesRead += o.size;
        return o.value;
    }

    boolean exists(String key) {
        return objects.containsKey(key);
    }

    void delete(String key) {
        if (objects.remove(key) != null) deletes++;
    }

    /** LIST paginado: devolve as chaves com o prefixo e conta as páginas pedidas. */
    List<String> list(String prefix) {
        Map<String, Obj> sub = objects.subMap(prefix, prefix + Character.MAX_VALUE);
        listRequests += Math.max(1, (sub.size() + LIST_PAGE - 1) / LIST_PAGE);
        return new ArrayList<>(sub.keySet());
    }

    long createdAt(String key) {
        return objects.get(key).createdAt;
    }

    long size(String key) {
        return objects.get(key).size;
    }

    long totalBytes(String prefix) {
        return objects.subMap(prefix, prefix + Character.MAX_VALUE).values().stream().mapToLong(Obj::size).sum();
    }

    int count(String prefix) {
        return objects.subMap(prefix, prefix + Character.MAX_VALUE).size();
    }

    void resetCounters() {
        puts = gets = deletes = listRequests = bytesWritten = bytesRead = 0;
    }
}
