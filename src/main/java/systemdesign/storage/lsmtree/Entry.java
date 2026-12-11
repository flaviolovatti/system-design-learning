package systemdesign.storage.lsmtree;

/**
 * Um registro gravado: chave, valor e número de sequência.
 *
 * O número de sequência cresce a cada escrita e decide quem ganha quando a mesma chave aparece
 * em vários lugares (memtable e SSTables): vale a versão de maior seq.
 *
 * Um DELETE não apaga nada: grava uma entrada com valor nulo, o TOMBSTONE. Ele "esconde" as
 * versões antigas que continuam nas SSTables mais velhas, e só some de verdade na compaction.
 */
public record Entry(String key, String value, long seq) {

    public boolean isTombstone() {
        return value == null;
    }

    /** Tamanho aproximado em disco: chave + valor + 8 bytes de seq + 1 byte de tipo. */
    public int sizeBytes() {
        return key.length() + (value == null ? 0 : value.length()) + 9;
    }

    @Override
    public String toString() {
        return key + "=" + (isTombstone() ? "✝" : value) + " (seq " + seq + ")";
    }
}
