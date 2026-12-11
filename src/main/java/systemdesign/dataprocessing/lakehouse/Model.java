package systemdesign.dataprocessing.lakehouse;

import java.util.BitSet;
import java.util.List;
import java.util.Set;

/**
 * As peças de um formato de tabela (no espírito do Apache Iceberg). Todas são objetos imutáveis no object store:
 *
 *   catálogo ──► metadados vN ──► snapshot atual ──► lista de manifestos ──► manifestos ──► arquivos de dados
 *
 *  - ARQUIVO DE DADOS: um bloco de linhas, em formato colunar (exemplo 44), com estatísticas min/max por coluna.
 *  - ARQUIVO DE DELETE: "no arquivo X, as linhas nas posições P estão apagadas" (merge-on-read).
 *  - MANIFESTO: o que um commit mudou: arquivos ADICIONADOS e REMOVIDOS, com as estatísticas de cada um,
 *    para o planejador decidir o que ler sem abrir os arquivos de dados.
 *  - SNAPSHOT: a tabela num instante = a lista de manifestos que valem até ali.
 *  - METADADOS: o histórico de snapshots e qual é o atual. Cada versão é um objeto novo.
 *  - CATÁLOGO: o único lugar mutável: o ponteiro "a versão atual dos metadados é tal arquivo", trocado por
 *    compare-and-swap. Esse ponteiro é o commit.
 */
final class Model {

    private Model() {
    }

    static final long DAY = 86_400;
    /** Premissas de tamanho: ~24 bytes por linha comprimida no colunar e 4 KB de cabeçalho/rodapé por arquivo. */
    static final long ROW_BYTES = 24, FILE_OVERHEAD = 4_096;

    /** Uma venda. ts em segundos; o "dia" é ts / 86.400. Valores em centavos. */
    record Row(long id, long ts, long customer, int region, long amount) {
        int day() {
            return (int) (ts / DAY);
        }
    }

    record DataFile(String path, int day, List<Row> rows,
                    long minTs, long maxTs, long minAmount, long maxAmount, long minCustomer, long maxCustomer) {

        static DataFile of(String path, int day, List<Row> rows) {
            long minTs = Long.MAX_VALUE, maxTs = Long.MIN_VALUE, minA = Long.MAX_VALUE, maxA = Long.MIN_VALUE, minC = Long.MAX_VALUE, maxC = Long.MIN_VALUE;
            for (Row r : rows) {
                minTs = Math.min(minTs, r.ts()); maxTs = Math.max(maxTs, r.ts());
                minA = Math.min(minA, r.amount()); maxA = Math.max(maxA, r.amount());
                minC = Math.min(minC, r.customer()); maxC = Math.max(maxC, r.customer());
            }
            return new DataFile(path, day, List.copyOf(rows), minTs, maxTs, minA, maxA, minC, maxC);
        }

        long size() {
            return FILE_OVERHEAD + rows.size() * ROW_BYTES;
        }
    }

    /** Merge-on-read: posições apagadas dentro de UM arquivo de dados. */
    record DeleteFile(String path, String dataFile, BitSet positions) {
        long size() {
            return 512 + positions.cardinality() * 8L;
        }
    }

    /** O que um commit mudou. Ler um manifesto é uma requisição ao object store. */
    record Manifest(String path, List<DataFile> addedData, Set<String> removedData,
                    List<DeleteFile> addedDeletes, Set<String> removedDeletes) {
        long size() {
            return 2_048 + 160L * (addedData.size() + removedData.size() + addedDeletes.size() + removedDeletes.size());
        }
    }

    record Snapshot(long id, long parentId, long timestamp, String operation, List<String> manifests) {
    }

    record TableMetadata(int version, List<Snapshot> snapshots, long currentSnapshotId) {
        Snapshot current() {
            return snapshot(currentSnapshotId);
        }

        Snapshot snapshot(long id) {
            for (Snapshot s : snapshots) if (s.id() == id) return s;
            return null;
        }

        long nextSnapshotId() {
            return snapshots.stream().mapToLong(Snapshot::id).max().orElse(0) + 1;
        }
    }
}
