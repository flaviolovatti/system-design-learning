package systemdesign.messaging.partitionedlog;

/**
 * Um registro gravado numa partição: a posição dele no log (offset) nunca muda.
 *
 * O offset é só um contador por partição (0, 1, 2, ...). Não existe offset "global" do tópico:
 * "offset 42" só faz sentido junto com o número da partição.
 *
 * {@code value == null} é um tombstone: na compaction, apaga a chave.
 */
public record Record(int partition, long offset, String key, String value, long timestampMs) {

    public boolean isTombstone() {
        return value == null;
    }

    String id() {
        return partition + ":" + offset;
    }
}
