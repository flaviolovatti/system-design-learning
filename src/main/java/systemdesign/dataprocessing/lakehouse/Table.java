package systemdesign.dataprocessing.lakehouse;

import systemdesign.dataprocessing.lakehouse.Model.DataFile;
import systemdesign.dataprocessing.lakehouse.Model.DeleteFile;
import systemdesign.dataprocessing.lakehouse.Model.Manifest;
import systemdesign.dataprocessing.lakehouse.Model.Row;
import systemdesign.dataprocessing.lakehouse.Model.Snapshot;
import systemdesign.dataprocessing.lakehouse.Model.TableMetadata;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Uma tabela em formato de tabela sobre o object store. Toda mudança segue o mesmo caminho:
 *
 *   1. grava os arquivos de dados novos (invisíveis: nenhum snapshot aponta para eles ainda);
 *   2. lê os metadados atuais (a "base") e confere se a mudança ainda faz sentido sobre ela;
 *   3. grava um manifesto, um snapshot e uma versão nova dos metadados (objetos novos, nada é editado);
 *   4. troca o ponteiro do catálogo de "base" para "nova versão" por compare-and-swap.
 *
 * Se outro escritor trocou o ponteiro antes, o CAS falha: relê a base, valida de novo e tenta outra vez
 * (concorrência otimista, como no exemplo 21). Os arquivos de dados do passo 1 são reaproveitados.
 */
final class Table {

    /** Uma mudança: o que entra e o que sai. Removidos que já não estiverem vivos na base = conflito. */
    record Change(String operation, List<DataFile> addData, Set<String> removeData,
                  List<DeleteFile> addDeletes, Set<String> removeDeletes) {
        static Change append(List<DataFile> files) {
            return new Change("append", files, Set.of(), List.of(), Set.of());
        }
    }

    /** O que a tabela vê num snapshot: arquivos vivos, deletes vivos e quantos manifestos foram lidos. */
    record Live(Map<String, DataFile> files, Map<String, DeleteFile> deletes, int manifestsRead) {
    }

    record Query(long tsFrom, long tsTo, long minAmount, long customer, boolean partitionPruning, boolean statsPruning) {
        static Query range(long from, long to) {
            return new Query(from, to, Long.MIN_VALUE, -1, true, true);
        }

        boolean matches(Row r) {
            return r.ts() >= tsFrom && r.ts() < tsTo && r.amount() >= minAmount && (customer < 0 || r.customer() == customer);
        }
    }

    record ScanResult(long rows, long amountSum, int filesTotal, int prunedByPartition, int prunedByStats, int filesRead,
                      long rowsRead, int deleteFilesRead, int manifestsRead, long bytesRead) {
    }

    final String name;
    final ObjectStore store;
    final Catalog catalog;
    private int fileSeq, metaSeq;
    int commits, attempts, conflicts;

    Table(String name, ObjectStore store, Catalog catalog) {
        this.name = name;
        this.store = store;
        this.catalog = catalog;
        String path = name + "/metadata/v00000.json";
        store.put(path, new TableMetadata(0, List.of(), 0), 1_024);
        catalog.create(name, path);
    }

    TableMetadata metadata() {
        return (TableMetadata) store.get(catalog.current(name));
    }

    String metadataPath() {
        return catalog.current(name);
    }

    // ---------- leitura ----------

    Live live(Snapshot s) {
        Map<String, DataFile> files = new LinkedHashMap<>();
        Map<String, DeleteFile> deletes = new LinkedHashMap<>();
        if (s == null) return new Live(files, deletes, 0);
        for (String mp : s.manifests()) {
            Manifest m = (Manifest) store.get(mp);
            for (String r : m.removedData()) files.remove(r);
            for (DataFile f : m.addedData()) files.put(f.path(), f);
            for (String r : m.removedDeletes()) deletes.remove(r);
            for (DeleteFile d : m.addedDeletes()) deletes.put(d.path(), d);
        }
        return new Live(files, deletes, s.manifests().size());
    }

    ScanResult scan(Query q) {
        return scan(metadata().current(), q);
    }

    ScanResult scan(Snapshot s, Query q) {
        long bytesBefore = store.bytesRead;
        Live live = live(s);
        Map<String, List<DeleteFile>> deletesByFile = new TreeMap<>();
        for (DeleteFile d : live.deletes().values()) deletesByFile.computeIfAbsent(d.dataFile(), k -> new ArrayList<>()).add(d);
        int byPart = 0, byStats = 0, read = 0, delRead = 0;
        long rowsRead = 0, rows = 0, sum = 0;
        long dayFrom = Math.floorDiv(q.tsFrom(), Model.DAY), dayTo = Math.floorDiv(q.tsTo() - 1, Model.DAY);
        for (DataFile f : live.files().values()) {
            if (q.partitionPruning() && (f.day() < dayFrom || f.day() > dayTo)) { byPart++; continue; }
            if (q.statsPruning() && (f.maxTs() < q.tsFrom() || f.minTs() >= q.tsTo() || f.maxAmount() < q.minAmount()
                    || (q.customer() >= 0 && (q.customer() < f.minCustomer() || q.customer() > f.maxCustomer())))) { byStats++; continue; }
            DataFile body = (DataFile) store.get(f.path());          // abrir o arquivo: 1 requisição
            read++;
            BitSet dead = new BitSet();
            for (DeleteFile d : deletesByFile.getOrDefault(f.path(), List.of())) {
                store.get(d.path());
                delRead++;
                dead.or(d.positions());
            }
            List<Row> rs = body.rows();
            for (int i = 0; i < rs.size(); i++) {
                rowsRead++;
                if (dead.get(i)) continue;
                Row r = rs.get(i);
                if (q.matches(r)) { rows++; sum += r.amount(); }
            }
        }
        return new ScanResult(rows, sum, live.files().size(), byPart, byStats, read, rowsRead, delRead, live.manifestsRead(), store.bytesRead - bytesBefore);
    }

    // ---------- escrita ----------

    /** Grava os arquivos de dados (passo 1). Ficam invisíveis até um commit apontar para eles. */
    List<DataFile> writeFiles(List<Row> rows, int rowsPerFile, Comparator<Row> sortWithinDay) {
        Map<Integer, List<Row>> byDay = new TreeMap<>();
        for (Row r : rows) byDay.computeIfAbsent(r.day(), d -> new ArrayList<>()).add(r);
        List<DataFile> out = new ArrayList<>();
        for (Map.Entry<Integer, List<Row>> e : byDay.entrySet()) {
            List<Row> day = e.getValue();
            if (sortWithinDay != null) day.sort(sortWithinDay);
            for (int i = 0; i < day.size(); i += rowsPerFile) {
                List<Row> chunk = day.subList(i, Math.min(day.size(), i + rowsPerFile));
                out.add(putFile(e.getKey(), chunk));
            }
        }
        return out;
    }

    DataFile putFile(int day, List<Row> rows) {
        DataFile f = DataFile.of(String.format("%s/data/day=%03d/f%06d.parquet", name, day, ++fileSeq), day, rows);
        store.put(f.path(), f, f.size());
        return f;
    }

    /** Um commit preparado sobre uma base: tudo gravado, falta só o CAS. */
    record Prepared(String basePath, String newPath, Change change) {
    }

    /** Passos 2 e 3. Devolve null se a mudança conflita com a base (arquivo a remover já não existe). */
    Prepared prepare(Change c) {
        String basePath = catalog.current(name);
        TableMetadata base = (TableMetadata) store.get(basePath);
        Live live = live(base.current());
        for (String r : c.removeData()) if (!live.files().containsKey(r)) return null;
        for (String r : c.removeDeletes()) if (!live.deletes().containsKey(r)) return null;
        for (DeleteFile d : c.addDeletes()) if (!live.files().containsKey(d.dataFile())) return null;
        int attempt = ++metaSeq;
        Manifest m = new Manifest(String.format("%s/metadata/manifest-%05d.avro", name, attempt), c.addData(), c.removeData(), c.addDeletes(), c.removeDeletes());
        store.put(m.path(), m, m.size());
        Snapshot cur = base.current();
        List<String> manifests = new ArrayList<>(cur == null ? List.of() : cur.manifests());
        manifests.add(m.path());
        long id = base.nextSnapshotId();
        Snapshot s = new Snapshot(id, cur == null ? 0 : cur.id(), store.now, c.operation(), List.copyOf(manifests));
        List<Snapshot> snaps = new ArrayList<>(base.snapshots());
        snaps.add(s);
        TableMetadata next = new TableMetadata(base.version() + 1, List.copyOf(snaps), id);
        String path = String.format("%s/metadata/v%05d-%05d.json", name, next.version(), attempt);
        store.put(path, next, 1_024 + 96L * snaps.size());
        return new Prepared(basePath, path, c);
    }

    /** Passo 4: o commit é só isto. */
    boolean tryCommit(Prepared p) {
        attempts++;
        boolean ok = catalog.compareAndSwap(name, p.basePath(), p.newPath());
        if (ok) commits++;
        return ok;
    }

    /** Commit com retentativa otimista. Devolve o número de tentativas, ou -1 se conflitou de verdade. */
    int commit(Change c) {
        for (int tries = 1; tries <= 50; tries++) {
            Prepared p = prepare(c);
            if (p == null) { conflicts++; return -1; }
            if (tryCommit(p)) return tries;
        }
        throw new IllegalStateException("não conseguiu commitar");
    }

    int append(List<Row> rows, int rowsPerFile) {
        return commit(Change.append(writeFiles(rows, rowsPerFile, null)));
    }

    // ---------- delete e update ----------

    record DeleteStats(int filesTouched, long rowsDeleted, long bytesWritten) {
    }

    /** Copy-on-write: reescreve inteiro cada arquivo que tem pelo menos uma linha apagada. */
    DeleteStats deleteCopyOnWrite(Predicate<Row> pred, Query hint) {
        long before = store.bytesWritten;
        Live live = live(metadata().current());
        List<DataFile> add = new ArrayList<>();
        Set<String> remove = new HashSet<>();
        Set<String> removeDel = new HashSet<>();
        long deleted = 0;
        for (DataFile f : candidates(live, hint)) {
            BitSet dead = deadRows(live, f);
            List<Row> keep = new ArrayList<>();
            boolean hit = false;
            List<Row> rows = ((DataFile) store.get(f.path())).rows();
            for (int i = 0; i < rows.size(); i++) {
                if (dead.get(i)) continue;
                if (pred.test(rows.get(i))) { hit = true; deleted++; } else keep.add(rows.get(i));
            }
            if (!hit) continue;
            remove.add(f.path());
            for (DeleteFile d : live.deletes().values()) if (d.dataFile().equals(f.path())) removeDel.add(d.path());
            if (!keep.isEmpty()) add.add(putFile(f.day(), keep));
        }
        commit(new Change("delete (copy-on-write)", add, remove, List.of(), removeDel));
        return new DeleteStats(remove.size(), deleted, store.bytesWritten - before);
    }

    /** Merge-on-read: grava só "estas posições morreram"; quem lê aplica na hora. */
    DeleteStats deleteMergeOnRead(Predicate<Row> pred, Query hint) {
        long before = store.bytesWritten;
        Live live = live(metadata().current());
        List<DeleteFile> adds = new ArrayList<>();
        long deleted = 0;
        for (DataFile f : candidates(live, hint)) {
            BitSet dead = deadRows(live, f);
            BitSet now = new BitSet();
            List<Row> rows = ((DataFile) store.get(f.path())).rows();
            for (int i = 0; i < rows.size(); i++) if (!dead.get(i) && pred.test(rows.get(i))) now.set(i);
            if (now.isEmpty()) continue;
            deleted += now.cardinality();
            DeleteFile d = new DeleteFile(String.format("%s/data/day=%03d/d%06d.parquet", name, f.day(), ++fileSeq), f.path(), now);
            store.put(d.path(), d, d.size());
            adds.add(d);
        }
        commit(new Change("delete (merge-on-read)", List.of(), Set.of(), adds, Set.of()));
        return new DeleteStats(adds.size(), deleted, store.bytesWritten - before);
    }

    private List<DataFile> candidates(Live live, Query hint) {
        List<DataFile> out = new ArrayList<>();
        for (DataFile f : live.files().values()) {
            if (hint != null && hint.customer() >= 0 && (hint.customer() < f.minCustomer() || hint.customer() > f.maxCustomer())) continue;
            out.add(f);
        }
        return out;
    }

    private BitSet deadRows(Live live, DataFile f) {
        BitSet dead = new BitSet();
        for (DeleteFile d : live.deletes().values()) if (d.dataFile().equals(f.path())) dead.or(d.positions());
        return dead;
    }

    // ---------- manutenção ----------

    record CompactStats(int filesBefore, int filesAfter, int deleteFilesRemoved, long bytesWritten) {
    }

    /** Junta arquivos pequenos (e aplica os deletes) em arquivos de até {@code targetRows} linhas, por dia. */
    CompactStats compact(int targetRows) {
        long before = store.bytesWritten;
        Live live = live(metadata().current());
        Map<Integer, List<Row>> byDay = new TreeMap<>();
        for (DataFile f : live.files().values()) {
            BitSet dead = deadRows(live, f);
            List<Row> rows = ((DataFile) store.get(f.path())).rows();
            for (int i = 0; i < rows.size(); i++) if (!dead.get(i)) byDay.computeIfAbsent(f.day(), d -> new ArrayList<>()).add(rows.get(i));
        }
        List<DataFile> add = new ArrayList<>();
        for (Map.Entry<Integer, List<Row>> e : byDay.entrySet()) {
            List<Row> rs = e.getValue();
            rs.sort(Comparator.comparingLong(Row::ts));
            for (int i = 0; i < rs.size(); i += targetRows) add.add(putFile(e.getKey(), rs.subList(i, Math.min(rs.size(), i + targetRows))));
        }
        commit(new Change("replace (compaction)", add, new HashSet<>(live.files().keySet()), List.of(), new HashSet<>(live.deletes().keySet())));
        return new CompactStats(live.files().size(), add.size(), live.deletes().size(), store.bytesWritten - before);
    }

    /** Reescreve a lista de manifestos num manifesto só (o planejamento passa a ler 1 em vez de centenas). */
    void rewriteManifests() {
        String basePath = catalog.current(name);
        TableMetadata base = (TableMetadata) store.get(basePath);
        Live live = live(base.current());
        int attempt = ++metaSeq;
        Manifest m = new Manifest(String.format("%s/metadata/manifest-%05d.avro", name, attempt),
                new ArrayList<>(live.files().values()), Set.of(), new ArrayList<>(live.deletes().values()), Set.of());
        store.put(m.path(), m, m.size());
        long id = base.nextSnapshotId();
        Snapshot s = new Snapshot(id, base.currentSnapshotId(), store.now, "replace (manifests)", List.of(m.path()));
        List<Snapshot> snaps = new ArrayList<>(base.snapshots());
        snaps.add(s);
        TableMetadata next = new TableMetadata(base.version() + 1, List.copyOf(snaps), id);
        String path = String.format("%s/metadata/v%05d-%05d.json", name, next.version(), attempt);
        store.put(path, next, 1_024 + 96L * snaps.size());
        tryCommit(new Prepared(basePath, path, null));
    }

    /** Voltar a tabela a um snapshot antigo: só um ponteiro novo. Nenhum dado é copiado. */
    void rollbackTo(long snapshotId) {
        String basePath = catalog.current(name);
        TableMetadata base = (TableMetadata) store.get(basePath);
        TableMetadata next = new TableMetadata(base.version() + 1, base.snapshots(), snapshotId);
        String path = String.format("%s/metadata/v%05d-%05d.json", name, next.version(), ++metaSeq);
        store.put(path, next, 1_024 + 96L * base.snapshots().size());
        tryCommit(new Prepared(basePath, path, null));
    }

    record ExpireStats(int snapshotsExpired, int filesDeleted, long bytesFreed) {
    }

    /** Esquece snapshots mais antigos que {@code keepLast} e apaga os arquivos que só eles usavam. */
    ExpireStats expireSnapshots(int keepLast) {
        String basePath = catalog.current(name);
        TableMetadata base = (TableMetadata) store.get(basePath);
        List<Snapshot> all = base.snapshots();
        if (all.size() <= keepLast) return new ExpireStats(0, 0, 0);
        List<Snapshot> keep = all.subList(all.size() - keepLast, all.size());
        Set<String> reachable = reachable(keep);
        Set<String> before = reachable(all);
        TableMetadata next = new TableMetadata(base.version() + 1, List.copyOf(keep), base.currentSnapshotId());
        String path = String.format("%s/metadata/v%05d-%05d.json", name, next.version(), ++metaSeq);
        store.put(path, next, 1_024 + 96L * keep.size());
        if (!tryCommit(new Prepared(basePath, path, null))) throw new IllegalStateException("concorrência no expire");
        int files = 0;
        long bytes = 0;
        for (String k : before) {
            if (reachable.contains(k) || !store.exists(k)) continue;
            bytes += store.size(k);
            store.delete(k);
            files++;
        }
        return new ExpireStats(all.size() - keepLast, files, bytes);
    }

    /** Tudo que algum dos snapshots ainda usa: seus manifestos e os arquivos de dados e de delete VIVOS em cada um. */
    Set<String> reachable(List<Snapshot> snaps) {
        Set<String> out = new HashSet<>();
        for (Snapshot s : snaps) {
            out.addAll(s.manifests());
            Live l = live(s);
            out.addAll(l.files().keySet());
            out.addAll(l.deletes().keySet());
        }
        return out;
    }

    record OrphanStats(int listed, int deleted, long bytesFreed) {
    }

    /**
     * Arquivos órfãos: gravados por commits que nunca aconteceram (escritor caiu antes do CAS, ou perdeu o CAS e
     * desistiu). Nenhum snapshot aponta para eles. Só é seguro apagar os mais velhos que a carência: um arquivo
     * novo pode ser de um commit que ainda vai acontecer.
     */
    OrphanStats removeOrphans(long graceMs) {
        TableMetadata cur = metadata();
        Set<String> reachable = reachable(cur.snapshots());
        List<String> all = store.list(name + "/data/");
        int deleted = 0;
        long bytes = 0;
        for (String k : all) {
            if (reachable.contains(k)) continue;
            if (store.now - store.createdAt(k) < graceMs) continue;
            bytes += store.size(k);
            store.delete(k);
            deleted++;
        }
        return new OrphanStats(all.size(), deleted, bytes);
    }

    long rowCount() {
        return scan(Query.range(Long.MIN_VALUE / 4, Long.MAX_VALUE / 4)).rows();
    }
}
