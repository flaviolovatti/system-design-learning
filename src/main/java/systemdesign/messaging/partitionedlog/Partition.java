package systemdesign.messaging.partitionedlog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Uma partição: um log só de append. Ler NÃO apaga nada; cada leitor guarda até onde leu (o offset).
 *
 *  - append: o registro vai para o fim e recebe o próximo offset.
 *  - read(offset, max): devolve a partir de um offset. Qualquer número de leitores, cada um no seu ponto.
 *  - retenção: apaga do COMEÇO (segmentos inteiros, por idade ou tamanho). O "log start offset" sobe.
 *  - compaction: guarda só o último registro de cada chave. Os offsets dos que ficam não mudam
 *    (o log passa a ter buracos), e um tombstone apaga a chave.
 */
public final class Partition {

    /** Registros por segmento. Num broker real, um segmento é um arquivo (1 GB por padrão no Kafka). */
    static final int SEGMENT_RECORDS = 100;

    final int id;
    private final TreeMap<Long, Record> log = new TreeMap<>();   // offset → registro (com buracos depois da compaction)
    private long nextOffset;

    Partition(int id) {
        this.id = id;
    }

    Record append(String key, String value, long now) {
        Record r = new Record(id, nextOffset++, key, value, now);
        log.put(r.offset(), r);
        return r;
    }

    /** Até {@code max} registros a partir de {@code fromOffset} (inclusive). */
    List<Record> read(long fromOffset, int max) {
        List<Record> out = new ArrayList<>(Math.min(max, 64));
        for (Record r : log.tailMap(fromOffset, true).values()) {
            if (out.size() >= max) break;
            out.add(r);
        }
        return out;
    }

    /** Offset do primeiro registro ainda guardado. */
    long startOffset() {
        return log.isEmpty() ? nextOffset : log.firstKey();
    }

    /** Offset que o próximo registro vai receber ("log end offset"). */
    long endOffset() {
        return nextOffset;
    }

    int size() {
        return log.size();
    }

    /** Retenção por tamanho: apaga segmentos inteiros do começo até sobrarem no máximo {@code keep} registros. */
    long applyRetention(int keep) {
        long deleted = 0;
        while (log.size() - SEGMENT_RECORDS >= keep) {
            long segStart = (log.firstKey() / SEGMENT_RECORDS) * SEGMENT_RECORDS;
            while (!log.isEmpty() && log.firstKey() < segStart + SEGMENT_RECORDS) {
                log.pollFirstEntry();
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * Compaction: para cada chave, fica só o registro mais novo. Tombstones apagam a chave
     * (aqui saem na hora; o Kafka os mantém por delete.retention.ms para leitores atrasados verem o delete).
     * O segmento ativo (o último) não é compactado, como no Kafka.
     */
    long compact() {
        long activeStart = (Math.max(0, nextOffset - 1) / SEGMENT_RECORDS) * SEGMENT_RECORDS;
        Map<String, Long> latest = new LinkedHashMap<>();
        for (Record r : log.values()) latest.put(r.key(), r.offset());
        long removed = 0;
        for (Record r : new ArrayList<>(log.headMap(activeStart, false).values())) {
            boolean superseded = !Long.valueOf(r.offset()).equals(latest.get(r.key()));
            if (superseded || r.isTombstone()) {
                log.remove(r.offset());
                removed++;
            }
        }
        return removed;
    }

    Map<String, String> materialize() {
        Map<String, String> view = new TreeMap<>();
        for (Record r : log.values()) {
            if (r.isTombstone()) view.remove(r.key());
            else view.put(r.key(), r.value());
        }
        return view;
    }
}
