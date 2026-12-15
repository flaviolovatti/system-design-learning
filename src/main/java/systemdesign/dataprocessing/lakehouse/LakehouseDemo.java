package systemdesign.dataprocessing.lakehouse;

import static systemdesign.common.Console.title;

import systemdesign.dataprocessing.lakehouse.Model.DataFile;
import systemdesign.dataprocessing.lakehouse.Model.Manifest;
import systemdesign.dataprocessing.lakehouse.Model.Row;
import systemdesign.dataprocessing.lakehouse.Model.Snapshot;
import systemdesign.dataprocessing.lakehouse.Model.TableMetadata;
import systemdesign.dataprocessing.lakehouse.SchemaEvolution.Field;
import systemdesign.dataprocessing.lakehouse.SchemaEvolution.OldFile;
import systemdesign.dataprocessing.lakehouse.SchemaEvolution.Resolve;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Demo do lakehouse com formato de tabela (no espírito do Apache Iceberg) em 9 cenários.
 * Acompanhe a saída junto com docs/dataprocessing/65-lakehouse-table-format.html.
 */
public class LakehouseDemo {

    static final long DAY = Model.DAY;
    static final int DAYS = 60, ROWS_PER_DAY = 3_000, CUSTOMERS = 20_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_rawLake();
        scenario2_anatomy();
        scenario3_concurrency();
        scenario4_timeTravel();
        scenario5_pruning();
        scenario6_deletes();
        scenario7_smallFiles();
        scenario8_expireAndOrphans();
        scenario9_schemaEvolution();
    }

    // ---------------------------------------------------------------------------------------

    static void scenario1_rawLake() {
        title("Cenário 1 — O data lake cru: a tabela é \"o que está no diretório\"");

        // (a) leitor durante a escrita de um lote de 10 arquivos (1 arquivo por segundo, um lote por minuto, 1 hora)
        ObjectStore store = new ObjectStore();
        RawLake raw = new RawLake(store, "raw/vendas/");
        Table table = new Table("vendas", store, new Catalog());
        Random rnd = new Random(1);
        int partialRaw = 0, partialTable = 0, readings = 0;
        long committedRows = 0;
        List<DataFile> pending = new ArrayList<>();
        for (int sec = 0; sec < 3_600; sec++) {
            store.now = sec * 1_000L;
            int inCycle = sec % 60;
            if (inCycle < 10) {
                List<Row> rows = rows(rnd, 100, 0, sec);
                raw.put(0, rows);
                pending.add(table.putFile(0, rows));
                if (inCycle == 9) {                                   // o lote termina: commit atômico
                    table.commit(Table.Change.append(new ArrayList<>(pending)));
                    pending.clear();
                    committedRows += 1_000;
                }
            }
            long rawCount = raw.count("raw/vendas/day=000/");
            long tableCount = table.rowCount();
            readings++;
            if (rawCount % 1_000 != 0) partialRaw++;
            if (tableCount != committedRows) partialTable++;
        }
        System.out.printf("  (a) 1 leitura por segundo durante 1 hora; a cada minuto, um lote de 10 arquivos gravados em 10 s%n");
        System.out.printf("      diretório cru: %s de %s leituras viram um lote pela metade (%.1f%%)%n", fmt(partialRaw), fmt(readings), 100.0 * partialRaw / readings);
        System.out.printf("      formato de tabela: %d leituras viram um lote pela metade (o lote só aparece no commit)%n", partialTable);

        // (b) reescrever uma partição enquanto outro escritor anexa
        int trials = 1_000, lostRaw = 0, lostTable = 0, retriesTable = 0;
        long lostRowsRaw = 0;
        for (int t = 0; t < trials; t++) {
            int when = t % 4;                                         // 0 antes, 1 entre listar e gravar, 2 entre gravar e apagar, 3 depois
            ObjectStore st = new ObjectStore();
            RawLake lake = new RawLake(st, "raw/x/");
            for (int i = 0; i < 20; i++) lake.put(5, rows(rnd, 100, 5, i));
            RawLake.Rewrite job = lake.new Rewrite("raw/x/day=005/");
            if (when == 0) lake.put(5, rows(rnd, 100, 5, 99));
            job.listAndRead();
            if (when == 1) lake.put(5, rows(rnd, 100, 5, 99));
            job.writeCompacted(5);
            if (when == 2) lake.put(5, rows(rnd, 100, 5, 99));
            job.deleteEverythingElse();
            if (when == 3) lake.put(5, rows(rnd, 100, 5, 99));
            long got = lake.count("raw/x/day=005/");
            if (got != 2_100) { lostRaw++; lostRowsRaw += 2_100 - got; }

            ObjectStore st2 = new ObjectStore();
            Table tb = new Table("x", st2, new Catalog());
            for (int i = 0; i < 20; i++) tb.commit(Table.Change.append(List.of(tb.putFile(5, rows(rnd, 100, 5, i)))));
            if (when == 0) tb.append(rows(rnd, 100, 5, 99), 100);
            Table.Live live = tb.live(tb.metadata().current());
            List<Row> all = new ArrayList<>();
            for (DataFile f : live.files().values()) all.addAll(f.rows());
            if (when == 1) tb.append(rows(rnd, 100, 5, 99), 100);
            DataFile merged = tb.putFile(5, all);
            Table.Prepared p = tb.prepare(new Table.Change("replace (compaction)", List.of(merged), new HashSet<>(live.files().keySet()), List.of(), Set.of()));
            if (when == 2) tb.append(rows(rnd, 100, 5, 99), 100);
            if (!tb.tryCommit(p)) {                                   // alguém commitou antes: valida e tenta de novo
                retriesTable++;
                tb.commit(p.change());
            }
            if (when == 3) tb.append(rows(rnd, 100, 5, 99), 100);
            if (tb.rowCount() != 2_100) lostTable++;
        }
        System.out.printf("  (b) %s reescritas de uma partição de 20 arquivos com 1 arquivo novo chegando num momento qualquer%n", fmt(trials));
        System.out.printf("      diretório cru (\"apaga tudo menos o novo\"): %d perderam dados (%s linhas no total)%n", lostRaw, fmt(lostRowsRaw));
        System.out.printf("      formato de tabela (remove só os arquivos que leu): %d perderam dados; %d precisaram de nova tentativa do CAS%n", lostTable, retriesTable);

        // (c) listar um diretório grande
        ObjectStore big = new ObjectStore();
        RawLake bigLake = new RawLake(big, "raw/big/");
        Table bigTable = new Table("big", big, new Catalog());
        List<DataFile> files = new ArrayList<>();
        for (int i = 0; i < 50_000; i++) {
            List<Row> one = rows(rnd, 1, 0, i);
            bigLake.put(0, one);
            files.add(bigTable.putFile(0, one));
        }
        bigTable.commit(Table.Change.append(files));
        big.resetCounters();
        bigLake.store.list("raw/big/day=000/");
        long listReq = big.listRequests;
        big.resetCounters();
        bigTable.live(bigTable.metadata().current());
        System.out.printf("  (c) planejar uma consulta numa partição com 50 mil arquivos: diretório cru = %d requisições de LIST;%n", listReq);
        System.out.printf("      formato de tabela = %d leituras (ponteiro → metadados → manifesto) e nenhum LIST%n", big.gets);
        System.out.println("  » Sem uma camada de metadados, o object store não sabe o que é \"a tabela agora\": só sabe quais objetos existem.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario2_anatomy() {
        title("Cenário 2 — Anatomia: o que um commit grava, e por que ele é atômico");
        ObjectStore store = new ObjectStore();
        Catalog catalog = new Catalog();
        Table t = new Table("vendas", store, catalog);
        Random rnd = new Random(2);
        t.append(rows(rnd, 1_000, 0, 0), 500);
        t.append(rows(rnd, 1_000, 1, 0), 500);
        t.deleteCopyOnWrite(r -> r.customer() % 50 == 0, null);
        for (String k : store.list("vendas/")) {
            Object o = store.get(k);
            String desc = switch (o) {
                case TableMetadata m -> String.format("metadados v%d: %d snapshot(s), atual = %d%s", m.version(), m.snapshots().size(), m.currentSnapshotId(),
                        k.equals(catalog.current("vendas")) ? "   ← o catálogo aponta para este" : "");
                case Manifest m -> String.format("manifesto: +%d arquivo(s), −%d arquivo(s)", m.addedData().size(), m.removedData().size());
                case DataFile f -> String.format("dados: %d linhas, ts %d..%d", f.rows().size(), f.minTs(), f.maxTs());
                default -> o.getClass().getSimpleName();
            };
            System.out.printf("    %-44s %s%n", k, desc);
        }
        TableMetadata m = t.metadata();
        for (Snapshot s : m.snapshots()) {
            System.out.printf("    snapshot %d (%s): %d manifesto(s), %s linhas visíveis%n", s.id(), s.operation(), s.manifests().size(), fmt(t.scan(s, Table.Query.range(0, Long.MAX_VALUE / 4)).rows()));
        }
        System.out.println("  » Nada foi editado: cada commit só criou objetos novos. O único passo que \"publica\" é trocar o ponteiro do catálogo.");
        System.out.println("  » Um arquivo que caiu no meio do commit fica órfão: nenhum snapshot aponta para ele, nenhum leitor o vê.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario3_concurrency() {
        title("Cenário 3 — Vários escritores: compare-and-swap no ponteiro e retentativa otimista");
        System.out.printf("  %-10s %12s %16s %18s %26s%n", "escritores", "commits", "tentativas/commit", "CAS que falharam", "objetos jogados fora (*)");
        for (int writers : new int[]{1, 2, 4, 8, 16}) {
            ObjectStore store = new ObjectStore();
            Catalog catalog = new Catalog();
            Table t = new Table("t", store, catalog);
            Random rnd = new Random(3);
            int[] left = new int[writers];
            java.util.Arrays.fill(left, 20);
            List<List<DataFile>> files = new ArrayList<>();
            for (int w = 0; w < writers; w++) files.add(t.writeFiles(rows(rnd, 50, w % DAYS, w), 50, null));
            int remaining = writers * 20;
            while (remaining > 0) {
                List<Integer> order = new ArrayList<>();
                List<Table.Prepared> prep = new ArrayList<>();
                for (int w = 0; w < writers; w++) if (left[w] > 0) { order.add(w); prep.add(t.prepare(Table.Change.append(files.get(w)))); }
                List<Integer> idx = new ArrayList<>();
                for (int i = 0; i < order.size(); i++) idx.add(i);
                Collections.shuffle(idx, rnd);
                for (int i : idx) {
                    if (t.tryCommit(prep.get(i))) {
                        int w = order.get(i);
                        left[w]--;
                        remaining--;
                        if (left[w] > 0) files.set(w, t.writeFiles(rows(rnd, 50, w % DAYS, w), 50, null));
                    }
                }
            }
            System.out.printf("  %-10d %12d %16.2f %18s %26s%n", writers, t.commits, (double) t.attempts / t.commits, fmt(catalog.casFailed), fmt(catalog.casFailed * 2));
        }

        System.out.println("  (*) cada tentativa que perde o CAS deixa 1 manifesto e 1 versão de metadados que ninguém vai usar");
        // conflito de verdade: compactação × delete do mesmo cliente nos mesmos arquivos
        ObjectStore store = new ObjectStore();
        Table t = new Table("c", store, new Catalog());
        Random rnd = new Random(4);
        List<Row> base = rows(rnd, 5_000, 0, 0);
        long victim = 777_777;                                           // um cliente com 1 compra em cada um dos 10 arquivos
        for (int i = 7; i < base.size(); i += 500) { Row r = base.get(i); base.set(i, new Row(r.id(), r.ts(), victim, r.region(), r.amount())); }
        for (int i = 0; i < 10; i++) t.append(base.subList(i * 500, i * 500 + 500), 500);
        long victimRows = base.stream().filter(r -> r.customer() == victim).count();
        Table.Live live = t.live(t.metadata().current());
        List<Row> all = new ArrayList<>();
        for (DataFile f : live.files().values()) all.addAll(f.rows());
        DataFile merged = t.putFile(0, all);                             // a compactação leu ANTES do delete
        Table.Change compaction = new Table.Change("replace (compaction)", List.of(merged), new HashSet<>(live.files().keySet()), List.of(), Set.of());
        t.deleteCopyOnWrite(r -> r.customer() == victim, null);           // o delete (LGPD) commita primeiro
        int result = t.commit(compaction);                                // a compactação valida a base nova
        long afterValidated = t.scan(new Table.Query(0, Long.MAX_VALUE / 4, Long.MIN_VALUE, victim, true, true)).rows();
        // sem validação: a compactação simplesmente substitui "o que existe" pelo que ela leu antes
        Table.Live now = t.live(t.metadata().current());
        t.commit(new Table.Change("replace (sem validar)", List.of(t.putFile(0, all)), new HashSet<>(now.files().keySet()), List.of(), Set.of()));
        long afterBlind = t.scan(new Table.Query(0, Long.MAX_VALUE / 4, Long.MIN_VALUE, victim, true, true)).rows();
        System.out.printf("  compactação lê 10 arquivos; antes de ela commitar, um delete apaga as %d compras do cliente %d nesses arquivos%n", victimRows, victim);
        System.out.printf("    com validação: commit da compactação = %s; compras do cliente na tabela = %d%n", result < 0 ? "CONFLITO (refazer a compactação)" : "ok", afterValidated);
        System.out.printf("    sem validação (substitui pelo que leu antes): compras do cliente na tabela = %d  ← o delete foi desfeito%n", afterBlind);
        System.out.println("  » Anexar nunca conflita: a retentativa só refaz os metadados. Conflito real é remover um arquivo que outro já removeu.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario4_timeTravel() {
        title("Cenário 4 — Viagem no tempo e rollback de um job com bug");
        ObjectStore store = new ObjectStore();
        Table t = new Table("vendas", store, new Catalog());
        Random rnd = new Random(5);
        long[] snapAtDay = new long[8];
        for (int day = 0; day < 7; day++) {
            for (int hour = 0; hour < 24; hour++) {
                store.now = (day * 24L + hour) * 3_600_000L;
                t.append(rowsAt(rnd, 125, day, hour), 125);
            }
            snapAtDay[day] = t.metadata().currentSnapshotId();
        }
        Table.Query all = Table.Query.range(0, Long.MAX_VALUE / 4);
        long correct = t.rowCount();
        long snapBefore = t.metadata().currentSnapshotId();
        Snapshot day3 = t.metadata().snapshot(snapAtDay[2]);
        System.out.printf("  7 dias, 1 commit por hora: %d snapshots, %s linhas hoje%n", t.metadata().snapshots().size(), fmt(correct));
        System.out.printf("  \"como estava no fim do dia 3?\": snapshot %d → %s linhas, lidas dos mesmos arquivos (nada foi copiado)%n", day3.id(), fmt(t.scan(day3, all).rows()));
        // job com bug: reprocessa o dia 6 e grava tudo duplicado
        List<Row> dup = new ArrayList<>();
        for (DataFile f : t.live(t.metadata().current()).files().values()) if (f.day() == 6) dup.addAll(f.rows());
        t.append(dup, 1_000);
        long wrong = t.rowCount();
        long bytesBefore = store.bytesWritten;
        t.rollbackTo(snapBefore);
        System.out.printf("  um job com bug duplica o dia 6: %s linhas. Rollback para o snapshot %d: %s linhas, gravando %s bytes (só metadados)%n",
                fmt(wrong), snapBefore, fmt(t.rowCount()), fmt(store.bytesWritten - bytesBefore));
        System.out.println("  » Como nenhum arquivo é editado, o passado continua inteiro no object store enquanto algum snapshot apontar para ele.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario5_pruning() {
        title("Cenário 5 — Poda: ler só os arquivos que podem ter a resposta (60 dias, 3.000 vendas/dia, arquivos de 500)");
        Random rnd = new Random(6);
        List<Row> data = new ArrayList<>();
        for (int d = 0; d < DAYS; d++) data.addAll(rows(rnd, ROWS_PER_DAY, d, 0));
        Table plain = build("plain", data, null);
        Table byAmount = build("amount", data, Comparator.comparingLong(Row::amount));
        Table byCustomer = build("customer", data, Comparator.comparingLong(Row::customer));
        long w0 = 20 * DAY, w1 = 27 * DAY;
        System.out.printf("  %-58s %8s %10s%n", "consulta", "arquivos", "lidos");
        line("semana 20–26, Hive (filtro só em ts, partição dt sem filtro)", plain.scan(new Table.Query(w0, w1, Long.MIN_VALUE, -1, false, false)));
        line("semana 20–26, Hive (o usuário lembrou de filtrar dt)", plain.scan(new Table.Query(w0, w1, Long.MIN_VALUE, -1, true, false)));
        line("semana 20–26, partição oculta day(ts): filtro só em ts", plain.scan(Table.Query.range(w0, w1)));
        line("semana 20–26 e valor ≥ R$ 450 (top 10%), arquivos sem ordem", plain.scan(new Table.Query(w0, w1, 45_000, -1, true, true)));
        line("semana 20–26 e valor ≥ R$ 450, ordenado por valor no dia", byAmount.scan(new Table.Query(w0, w1, 45_000, -1, true, true)));
        long cust = data.get(4_242).customer();
        line("um cliente nos 60 dias, ordenado por valor", byAmount.scan(new Table.Query(0, DAYS * DAY, Long.MIN_VALUE, cust, true, true)));
        line("um cliente nos 60 dias, ordenado por cliente", byCustomer.scan(new Table.Query(0, DAYS * DAY, Long.MIN_VALUE, cust, true, true)));
        System.out.println("  » As estatísticas min/max ficam nos manifestos: o planejador descarta arquivos sem abri-los.");
        System.out.println("  » Ordenar por uma coluna estreita os intervalos dela (e só dela). Escolhe-se pela consulta mais comum.");
    }

    static void line(String label, Table.ScanResult r) {
        System.out.printf("  %-58s %8d %10d   (%s linhas no resultado)%n", label, r.filesTotal(), r.filesRead(), fmt(r.rows()));
    }

    static Table build(String name, List<Row> data, Comparator<Row> sort) {
        Table t = new Table(name, new ObjectStore(), new Catalog());
        t.commit(Table.Change.append(t.writeFiles(new ArrayList<>(data), 500, sort)));
        return t;
    }

    // ---------------------------------------------------------------------------------------

    static void scenario6_deletes() {
        title("Cenário 6 — Apagar e atualizar: copy-on-write × merge-on-read");
        Random rnd = new Random(7);
        List<Row> data = new ArrayList<>();
        for (int d = 0; d < DAYS; d++) data.addAll(rows(rnd, ROWS_PER_DAY, d, 0));
        List<Long> victims = new ArrayList<>();
        for (int i = 0; i < 10; i++) victims.add(data.get(rnd.nextInt(data.size())).customer());
        System.out.printf("  %-18s %22s %22s %24s%n", "", "bytes gravados (10 LGPD)", "linhas lidas num scan", "arquivos de delete lidos");
        for (boolean cow : new boolean[]{true, false}) {
            Table t = build(cow ? "cow" : "mor", data, null);
            ObjectStore st = t.store;
            st.resetCounters();
            long rowsDel = 0, filesTouched = 0;
            for (long v : victims) {
                Table.DeleteStats s = cow ? t.deleteCopyOnWrite(r -> r.customer() == v, null) : t.deleteMergeOnRead(r -> r.customer() == v, null);
                rowsDel += s.rowsDeleted();
                filesTouched += s.filesTouched();
            }
            long written = st.bytesWritten;
            Table.ScanResult r = t.scan(Table.Query.range(0, DAYS * DAY));
            System.out.printf("  %-18s %22s %22s %24d   (%d compras apagadas, %d arquivos tocados)%n", cow ? "copy-on-write" : "merge-on-read",
                    kb(written), fmt(r.rowsRead()), r.deleteFilesRead(), rowsDel, filesTouched);
            if (!cow) {
                Table.CompactStats c = t.compact(500);
                Table.ScanResult after = t.scan(Table.Query.range(0, DAYS * DAY));
                System.out.printf("  %-18s compactação: %d arquivos + %d de delete → %d arquivos, %s gravados; scan lê %s linhas, %d deletes%n", "",
                        c.filesBefore(), c.deleteFilesRemoved(), c.filesAfter(), kb(c.bytesWritten()), fmt(after.rowsRead()), after.deleteFilesRead());
            }
        }
        // apagar 30% das linhas de uma vez
        for (boolean cow : new boolean[]{true, false}) {
            Table t = build(cow ? "cow30" : "mor30", data, null);
            t.store.resetCounters();
            Table.DeleteStats s = cow ? t.deleteCopyOnWrite(r -> r.region() == 0 || r.id() % 10 == 1, null) : t.deleteMergeOnRead(r -> r.region() == 0 || r.id() % 10 == 1, null);
            System.out.printf("  apagar %s linhas (%.0f%%) com %s: %s gravados%n", fmt(s.rowsDeleted()), 100.0 * s.rowsDeleted() / data.size(), cow ? "copy-on-write" : "merge-on-read", kb(t.store.bytesWritten));
        }
        System.out.println("  » Copy-on-write paga na escrita (reescreve o arquivo inteiro por 1 linha) e deixa a leitura limpa.");
        System.out.println("  » Merge-on-read grava quase nada, e cada leitura passa a abrir os arquivos de delete, até a compactação.");
    }

    // ---------------------------------------------------------------------------------------

    static final long GET_MS = 15;   // premissa: uma requisição GET ao object store leva ~15 ms

    static Table streamingTable;

    static void scenario7_smallFiles() {
        title("Cenário 7 — Streaming: um commit a cada 10 s vira milhares de arquivos pequenos");
        ObjectStore store = new ObjectStore();
        Table t = new Table("cliques", store, new Catalog());
        Random rnd = new Random(8);
        for (int i = 0; i < 6 * 360; i++) {                                // 6 horas, a cada 10 s
            store.now = i * 10_000L;
            t.append(rowsAt(rnd, 20, 0, i / 360), 20);
        }
        Table.Query hour = Table.Query.range(2 * 3_600, 3 * 3_600);
        reportSmall("antes (6 h de streaming)", t, hour);
        Table.CompactStats c = t.compact(5_000);
        reportSmall("depois de compactar", t, hour);
        t.rewriteManifests();
        reportSmall("e de reescrever os manifestos", t, hour);
        System.out.printf("  compactação: %d arquivos → %d, gravando %s%n", c.filesBefore(), c.filesAfter(), kb(c.bytesWritten()));
        System.out.printf("  premissa do tempo: %d ms por requisição ao object store, em série (o planejamento lê os manifestos um a um)%n", GET_MS);
        System.out.println("  » Cada commit pequeno cria 1 arquivo de dados, 1 manifesto e 1 versão de metadados. O custo aparece na leitura.");
        streamingTable = t;
    }

    static void reportSmall(String label, Table t, Table.Query q) {
        t.store.resetCounters();
        Table.ScanResult r = t.scan(q);
        long gets = t.store.gets;
        System.out.printf("  %-32s arquivos %5d · manifestos lidos %5d · arquivos abertos %4d · GETs %5d · ~%5.1f s%n",
                label, r.filesTotal(), r.manifestsRead(), r.filesRead(), gets, gets * GET_MS / 1000.0);
    }

    // ---------------------------------------------------------------------------------------

    static void scenario8_expireAndOrphans() {
        title("Cenário 8 — Limpeza: expirar snapshots e apagar órfãos (com carência)");
        Table t = streamingTable;
        ObjectStore store = t.store;
        String data = t.name + "/data/";
        long total = store.totalBytes(data);
        Set<String> live = new HashSet<>(t.live(t.metadata().current()).files().keySet());
        long liveBytes = live.stream().mapToLong(store::size).sum();
        System.out.printf("  depois do cenário 7: %d snapshots; %s em arquivos de dados, dos quais %s são da versão atual%n",
                t.metadata().snapshots().size(), kb(total), kb(liveBytes));
        Table.ExpireStats e = t.expireSnapshots(2);
        System.out.printf("  expirar tudo antes da compactação (manter os 2 últimos snapshots): %d snapshots esquecidos, %d arquivos apagados, %s liberados%n",
                e.snapshotsExpired(), e.filesDeleted(), kb(e.bytesFreed()));
        System.out.printf("  em disco agora: %s (viagem no tempo só até o snapshot mais antigo que sobrou)%n", kb(store.totalBytes(data)));

        // órfãos: um escritor caiu depois de gravar e antes do commit; outro está commitando AGORA
        Random rnd = new Random(9);
        store.now = 30L * 3_600_000;                                        // dia seguinte
        t.writeFiles(rowsAt(rnd, 600, 0, 7), 20, null);                     // 30 arquivos que nunca serão commitados
        store.now += 2L * 3_600_000;                                        // 2 h depois
        List<DataFile> inFlight = t.writeFiles(rowsAt(rnd, 100, 0, 8), 20, null);   // commit em andamento
        int[] graces = {0, 3_600_000};
        for (int g : graces) {
            Set<String> inflightPaths = new HashSet<>();
            for (DataFile f : inFlight) inflightPaths.add(f.path());
            OrphanCheck o = checkOrphans(t, inflightPaths, g);
            System.out.printf("  remover órfãos com carência de %s: %d arquivos apagados; do commit em andamento, %d apagados%s%n",
                    g == 0 ? "0" : "1 h", o.deleted(), o.inFlightDeleted(), o.inFlightDeleted() > 0 ? "  ← o commit vai publicar arquivos que não existem" : "");
        }
        System.out.println("  » Órfão é o que nenhum snapshot alcança. Mas um arquivo recém-gravado pode ser de um commit que ainda vai acontecer.");
    }

    record OrphanCheck(int deleted, int inFlightDeleted) {
    }

    /** A mesma regra de Table.removeOrphans, sem apagar: conta o que seria apagado e quanto disso é de um commit em andamento. */
    static OrphanCheck checkOrphans(Table t, Set<String> inFlight, long grace) {
        Set<String> reachable = t.reachable(t.metadata().snapshots());
        int deleted = 0, inflightDeleted = 0;
        for (String k : t.store.list(t.name + "/data/")) {
            if (reachable.contains(k)) continue;
            if (t.store.now - t.store.createdAt(k) < grace) continue;
            deleted++;
            if (inFlight.contains(k)) inflightDeleted++;
        }
        return new OrphanCheck(deleted, inflightDeleted);
    }

    // ---------------------------------------------------------------------------------------

    static void scenario9_schemaEvolution() {
        title("Cenário 9 — Evolução de schema com arquivos antigos (1.000 linhas gravadas com o schema v1)");
        List<Field> v1 = List.of(new Field(1, "id"), new Field(2, "regiao"), new Field(3, "valor"));
        OldFile file = new OldFile(v1, SchemaEvolution.sampleRows(1_000));
        String[] labels = {"renomear valor → valor_centavos", "adicionar moeda no meio", "apagar regiao e criar outra regiao", "reordenar (valor antes de regiao)"};
        List<List<Field>> schemas = List.of(
                List.of(new Field(1, "id"), new Field(2, "regiao"), new Field(3, "valor_centavos")),
                List.of(new Field(1, "id"), new Field(4, "moeda"), new Field(2, "regiao"), new Field(3, "valor")),
                List.of(new Field(1, "id"), new Field(3, "valor"), new Field(5, "regiao")),
                List.of(new Field(1, "id"), new Field(3, "valor"), new Field(2, "regiao")));
        System.out.printf("  %-38s %12s %12s %12s%n", "mudança", "por posição", "por nome", "por id");
        for (int i = 0; i < labels.length; i++) {
            List<Field> cur = schemas.get(i);
            System.out.printf("  %-38s", labels[i]);
            for (Resolve how : Resolve.values()) {
                double w = SchemaEvolution.wrongFraction(how, cur, file, SchemaEvolution::byIdentity);
                System.out.printf(" %11.1f%%", 100 * w);
            }
            System.out.println();
        }
        System.out.println("  valores lidos errado (diferentes do que a coluna significa) sobre todos os valores do schema atual");
        System.out.println("  » Por nome, a 'regiao' nova ressuscita os valores da antiga; por posição, qualquer mudança de ordem embaralha tudo.");
        System.out.println("  » Ids que nunca são reaproveitados tornam renomear, reordenar e apagar mudanças só de metadados.");
    }

    // ---------------------------------------------------------------------------------------

    static long nextId = 1;

    static List<Row> rows(Random rnd, int n, int day, int salt) {
        List<Row> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long ts = day * DAY + rnd.nextInt((int) DAY);
            long amount = 500 + (long) (Math.exp(rnd.nextGaussian() * 0.9) * 9_000);
            out.add(new Row(nextId++, ts, rnd.nextInt(CUSTOMERS), rnd.nextInt(5), Math.min(amount, 500_000)));
        }
        return out;
    }

    static List<Row> rowsAt(Random rnd, int n, int day, int hour) {
        List<Row> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long ts = day * DAY + hour * 3_600L + rnd.nextInt(3_600);
            out.add(new Row(nextId++, ts, rnd.nextInt(CUSTOMERS), rnd.nextInt(5), 500 + rnd.nextInt(20_000)));
        }
        return out;
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String kb(long bytes) {
        return bytes >= 1_048_576 ? String.format("%.1f MB", bytes / 1_048_576.0) : String.format("%.1f KB", bytes / 1024.0);
    }
}
