package systemdesign.dataprocessing.cdc;

import static systemdesign.common.Console.title;

import systemdesign.dataprocessing.cdc.Database.Change;
import systemdesign.dataprocessing.cdc.Database.Op;
import systemdesign.dataprocessing.cdc.Database.Row;
import systemdesign.dataprocessing.cdc.Database.Write;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo de change data capture (CDC) em 7 cenários.
 * Acompanhe a saída junto com docs/dataprocessing/38-change-data-capture.html.
 *
 * O problema: o banco é a fonte da verdade, mas outros sistemas precisam de uma cópia dos dados
 * (um índice de busca, um cache, um data warehouse). Como manter a cópia em dia?
 * Nos cenários 1 a 3, a mesma carga (20 mil transações em 10 minutos sobre 1.000 produtos) passa
 * por três jeitos de sincronizar, e no fim a cópia é comparada com o banco.
 */
public class CdcDemo {

    static final int PRODUCTS = 1_000, TXS = 20_000;
    static final long DURATION_MS = 600_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        Workload w = new Workload(PRODUCTS, TXS, DURATION_MS, 38);
        scenario1_dualWrite(w);
        scenario2_polling(w);
        Database db = scenario3_cdc(w);
        scenario4_snapshot();
        scenario5_partitionsAndIdempotency(db);
        scenario6_replicationSlot(db);
        scenario7_outbox();
    }

    /** A aplicação grava no banco e depois no índice. Falhas e ordem de chegada estragam a cópia. */
    static void scenario1_dualWrite(Workload w) {
        title("Cenário 1 — Dupla escrita: a aplicação grava no banco e depois no índice de busca");
        System.out.printf("  20.000 transações em 10 min sobre 1.000 produtos; índice começa igual ao banco%n");
        System.out.printf("  %-38s %14s %16s %18s%n", "", "escritas falhas", "chegaram fora", "linhas divergentes");
        for (int variant = 0; variant < 4; variant++) {
            double failRate = variant == 1 ? 0 : 0.01;
            boolean retry = variant == 3;
            int maxDelay = variant == 0 ? 0 : 50;
            Random rnd = new Random(1);
            Database db = w.freshDatabase();
            Map<Integer, Integer> index = copy(db);
            record IdxWrite(long arrival, Change c) { }
            List<IdxWrite> writes = new ArrayList<>();
            int failed = 0;
            for (Workload.Tx tx : w.txs) {
                for (Change c : db.commit(tx.writes(), tx.start(), tx.commit())) {
                    long delay = 1 + (maxDelay == 0 ? 0 : rnd.nextInt(maxDelay));
                    if (rnd.nextDouble() < failRate) {                                // timeout no índice, processo cai...
                        failed++;
                        if (!retry) continue;
                        delay += 1_000;                                               // retenta 1 s depois
                    }
                    writes.add(new IdxWrite(tx.commit() + delay, c));
                }
            }
            writes.sort(Comparator.comparingLong(IdxWrite::arrival));
            Map<Integer, Long> lastLsn = new HashMap<>();
            int reordered = 0;
            for (IdxWrite iw : writes) {
                Change c = iw.c();
                Long prev = lastLsn.get(c.key());
                if (prev != null && prev > c.lsn()) reordered++;                    // uma escrita velha chegou depois de uma nova
                lastLsn.put(c.key(), Math.max(prev == null ? 0 : prev, c.lsn()));
                apply(index, c);
            }
            String label = variant == 0 ? "1% das escritas no índice falham" : variant == 1 ? "sem falhas, atraso de 1 a 50 ms" : variant == 2 ? "falhas de 1% e atraso de 1 a 50 ms" : "idem, retentando a falha 1 s depois";
            System.out.printf("  %-38s %14s %16s %18s%n", label, fmt(failed), fmt(reordered), fmt(diverged(db, index)));
        }
        System.out.println("  » Dupla escrita não é atômica: se a segunda escrita falha, a cópia fica para trás e ninguém percebe.");
        System.out.println("  » E não é ordenada: uma escrita velha pode chegar depois de uma nova e deixar o índice errado");
        System.out.println("    até a próxima escrita daquela linha (aqui, todas foram consertadas antes do fim).");
        System.out.println("  » Retentar zerou a divergência no fim, mas aumentou as chegadas fora de ordem: a retentativa chega 1 s");
        System.out.println("    depois e passa por cima do que veio entre uma e outra.");
        System.out.println("  » A divergência é menor que o número de falhas porque a próxima escrita da mesma linha conserta a cópia;");
        System.out.println("    sobram as linhas que não mudaram mais. Num produto que nunca mais muda, o erro fica para sempre.");
    }

    /** Um job lê a cada segundo as linhas com updated_at maior que o último visto. */
    static void scenario2_polling(Workload w) {
        title("Cenário 2 — Polling: SELECT ... WHERE updated_at > :ultimo a cada 1 s");
        System.out.printf("  %-34s %10s %13s %10s %9s %9s %10s %10s%n", "", "consultas", "linhas lidas", "deletes", "antigas", "faltando", "atraso", "p99");
        for (long safety : new long[]{0, 5_000}) {
            Database db = w.freshDatabase();
            Map<Integer, Integer> index = copy(db);
            Map<Integer, Long> commitOf = new HashMap<>();
            long lastSeen = -1_000;                                            // a cópia começa em dia com a carga inicial
            int queries = 0, returned = 0, txi = 0;
            List<Long> lags = new ArrayList<>();
            long end = DURATION_MS + 10_000;
            for (long poll = 1_000; poll <= end; poll += 1_000) {
                while (txi < w.txs.size() && w.txs.get(txi).commit() <= poll) {
                    Workload.Tx tx = w.txs.get(txi++);
                    for (Change c : db.commit(tx.writes(), tx.start(), tx.commit())) commitOf.put(c.key(), c.commitTime());
                }
                queries++;
                long from = safety == 0 ? lastSeen : lastSeen - safety;
                long maxSeen = lastSeen;
                for (Row r : db.rows().values()) {
                    boolean match = safety == 0 ? r.updatedAt() > from : r.updatedAt() >= from;
                    if (!match) continue;
                    returned++;
                    Integer cur = index.get(r.id());
                    if (cur == null || cur != r.price()) lags.add(poll - commitOf.getOrDefault(r.id(), poll));
                    index.put(r.id(), r.price());
                    maxSeen = Math.max(maxSeen, r.updatedAt());
                }
                lastSeen = maxSeen;
            }
            int[] d = divergence(db, index);
            Collections.sort(lags);
            String label = safety == 0 ? "updated_at > último" : "updated_at >= último − 5 s (janela)";
            System.out.printf("  %-34s %10s %13s %10s %9s %9s %8.0f ms %7s ms%n", label, fmt(queries), fmt(returned), fmt(d[0]), fmt(d[1]), fmt(d[2]),
                    lags.stream().mapToLong(Long::longValue).average().orElse(0), fmt(lags.get((int) (lags.size() * 0.99))));
        }
        System.out.println("  deletes = linhas apagadas no banco que continuam no índice · antigas = preço desatualizado · faltando = inserções que não chegaram");
        System.out.println("  » Um DELETE não deixa linha para o SELECT achar: o polling nunca vê remoções (a não ser com soft delete).");
        System.out.println("  » updated_at é o instante do COMEÇO da transação (now()). Uma transação de 3 s commita com um updated_at");
        System.out.println("    que o poller já deixou para trás. A janela de 5 s recupera tudo aqui (a transação mais longa tem 3 s), relendo 5,9 vezes mais linhas.");
    }

    /** Um leitor segue o log de transações, na ordem de commit. */
    static Database scenario3_cdc(Workload w) {
        title("Cenário 3 — CDC: ler o log de transações (WAL) a cada 100 ms");
        Database db = w.freshDatabase();
        Map<Integer, Integer> index = copy(db);
        long lastLsn = db.currentLsn();
        int txi = 0, events = 0, deletes = 0;
        List<Long> lags = new ArrayList<>();
        for (long read = 100; read <= DURATION_MS + 10_000; read += 100) {
            while (txi < w.txs.size() && w.txs.get(txi).commit() <= read) {
                Workload.Tx tx = w.txs.get(txi++);
                db.commit(tx.writes(), tx.start(), tx.commit());
            }
            for (Change c : db.readAfter(lastLsn, 100_000)) {
                apply(index, c);
                lastLsn = c.lsn();
                events++;
                if (c.op() == Op.DELETE) deletes++;
                lags.add(read - c.commitTime());
            }
        }
        Collections.sort(lags);
        System.out.printf("  eventos lidos do log: %s (%s deletes) · linhas divergentes no fim: %d%n", fmt(events), fmt(deletes), diverged(db, index));
        System.out.printf("  atraso do commit até o índice: média %.0f ms · p99 %d ms%n", lags.stream().mapToLong(Long::longValue).average().orElse(0), lags.get((int) (lags.size() * 0.99)));
        System.out.println("  exemplo de evento:");
        Change ex = db.wal().stream().filter(c -> c.op() == Op.UPDATE).skip(200).findFirst().orElseThrow();
        System.out.printf("    {lsn: %d, op: %s, before: {id: %d, price: %d}, after: {id: %d, price: %d}, commit: %d ms}%n",
                ex.lsn(), ex.op(), ex.before().id(), ex.before().price(), ex.after().id(), ex.after().price(), ex.commitTime());
        System.out.println("  » O log tem tudo o que o polling perde: deletes, a ordem real de commit e o antes e depois de cada linha.");
        System.out.println("  » A transação de 3 s aparece no log quando commita, no lugar certo. Rollbacks não aparecem.");
        System.out.println("  » E a aplicação não muda nada: quem escreve no banco nem sabe que existe uma cópia.");
        return db;
    }

    /** A cópia começa de uma foto da tabela. Onde o streaming tem que começar para não abrir um buraco? */
    static void scenario4_snapshot() {
        title("Cenário 4 — Snapshot inicial + streaming (100 mil linhas, cópia leva 30 s, 200 escritas/s durante a cópia)");
        int rowsN = 100_000;
        Random rnd = new Random(4);
        record W(long time, Write w) { }
        List<W> during = new ArrayList<>();
        for (int i = 0; i < 6_000; i++) {
            int id = 1 + rnd.nextInt(rowsN);
            during.add(new W((long) (rnd.nextDouble() * 30_000), rnd.nextDouble() < 0.05 ? new Write(Op.DELETE, id, 0) : new Write(Op.UPDATE, id, 10 + rnd.nextInt(990))));
        }
        during.sort(Comparator.comparingLong(W::time));
        System.out.printf("  %-48s %18s %26s%n", "", "linhas divergentes", "voltaram no tempo (transit.)");
        for (int mode = 0; mode < 3; mode++) {
            Database db = new Database();
            List<Write> init = new ArrayList<>();
            for (int i = 1; i <= rowsN; i++) init.add(new Write(Op.INSERT, i, 100));
            db.commit(init, -1, -1);
            long lsn0 = db.currentLsn();
            Map<Integer, Integer> consistent = copy(db);                     // foto MVCC no LSN de início
            Map<Integer, Integer> index = new HashMap<>();
            Map<Integer, Long> copiedAt = new HashMap<>();
            int wi = 0;
            for (int id = 1; id <= rowsN; id++) {
                long t = (long) ((id - 1) * 30_000.0 / rowsN);
                while (wi < during.size() && during.get(wi).time() <= t) {
                    W x = during.get(wi++);
                    db.commit(List.of(x.w()), x.time(), x.time());
                }
                Row r = db.rows().get(id);
                copiedAt.put(id, t);
                if (mode == 2) { Integer v = consistent.get(id); if (v != null) index.put(id, v); }
                else if (r != null) index.put(id, r.price());
            }
            while (wi < during.size()) { W x = during.get(wi++); db.commit(List.of(x.w()), x.time(), x.time()); }
            long startLsn = mode == 0 ? db.currentLsn() : lsn0;                 // naive: começa a ler o log no FIM da cópia
            int regressions = 0;
            for (Change c : db.readAfter(startLsn, Integer.MAX_VALUE)) {
                if (mode == 1 && c.commitTime() < copiedAt.get(c.key())) regressions++;   // reaplicou algo que a cópia já tinha
                apply(index, c);
            }
            String label = mode == 0 ? "copiar a tabela e depois ler o log de AGORA" : mode == 1 ? "anotar o LSN, copiar (sem foto) e ler dali" : "foto consistente no LSN + ler o log desde ele";
            System.out.printf("  %-48s %18s %26s%n", label, fmt(diverged(db, index)), fmt(regressions));
        }
        System.out.println("  » Começar a ler o log depois da cópia abre um buraco: o que mudou durante a cópia nunca chega.");
        System.out.println("  » Anotando o LSN ANTES de copiar e lendo dali, tudo converge; sem uma foto consistente, a cópia");
        System.out.println("    pode mostrar por um tempo um valor mais velho do que já mostrou (o evento antigo é reaplicado).");
        System.out.println("  » Debezium: snapshot em REPEATABLE READ com o LSN do slot; ou o snapshot incremental por blocos (DBLog).");
    }

    /** Eventos num log particionado; consumidores que reprocessam depois de cair. */
    static void scenario5_partitionsAndIdempotency(Database db) {
        title("Cenário 5 — Publicar os eventos num log particionado e consumir sem duplicar");
        List<Change> events = db.wal().subList(1_000, db.wal().size());              // pula a carga inicial
        System.out.printf("  %s eventos em 8 partições, consumidores em ritmos diferentes%n", fmt(events.size()));
        System.out.printf("  %-32s %26s %20s%n", "", "eventos aplicados fora de ordem", "linhas divergentes");
        for (boolean byKey : new boolean[]{false, true}) {
            List<List<Change>> parts = new ArrayList<>();
            for (int p = 0; p < 8; p++) parts.add(new ArrayList<>());
            int rr = 0;
            for (Change c : events) parts.get(byKey ? Math.floorMod(Integer.hashCode(c.key()) * 0x9E3779B9, 8) : rr++ % 8).add(c);
            Random rnd = new Random(5);
            Map<Integer, Integer> index = new HashMap<>();
            Map<Integer, Long> last = new HashMap<>();
            int[] pos = new int[8];
            int out = 0, remaining = events.size();
            while (remaining > 0) {
                int p = rnd.nextInt(8);
                if (pos[p] >= parts.get(p).size()) continue;
                for (int k = 0; k < 1 + rnd.nextInt(20) && pos[p] < parts.get(p).size(); k++) {
                    Change c = parts.get(p).get(pos[p]++);
                    remaining--;
                    Long prev = last.get(c.key());
                    if (prev != null && prev > c.lsn()) out++;
                    last.merge(c.key(), c.lsn(), Math::max);
                    apply(index, c);
                }
            }
            Map<Integer, Integer> expected = new HashMap<>();
            for (Change c : events) apply(expected, c);
            int div = 0;
            for (Integer k : union(expected, index)) if (!java.util.Objects.equals(expected.get(k), index.get(k))) div++;
            System.out.printf("  %-32s %26s %20s%n", byKey ? "partição = hash(id do produto)" : "partição em rodízio", fmt(out), fmt(div));
        }
        System.out.println();
        System.out.println("  consumidor que grava o histórico de preços, faz commit do offset a cada 500 e cai a cada ~2.000 eventos:");
        for (boolean guard : new boolean[]{false, true}) {
            Random rnd = new Random(55);
            Map<Integer, Long> lastApplied = new HashMap<>();
            long historyRows = 0, committed = 0, sinceCrash = 0, redelivered = 0;
            int i = 0;
            while (i < events.size()) {
                Change c = events.get(i);
                if (!guard || c.lsn() > lastApplied.getOrDefault(c.key(), 0L)) {
                    if (c.op() != Op.DELETE) historyRows++;
                    lastApplied.put(c.key(), c.lsn());
                }
                i++;
                if (i % 500 == 0) committed = i;
                if (++sinceCrash >= 1_800 + rnd.nextInt(400)) {                 // cai: volta do último offset commitado
                    redelivered += i - committed;
                    i = (int) committed;
                    sinceCrash = 0;
                }
            }
            long expectedRows = events.stream().filter(c -> c.op() != Op.DELETE).count();
            System.out.printf("    %-40s reentregues %6s · linhas no histórico %7s (esperado %s)%n",
                    guard ? "ignora lsn ≤ último aplicado da chave" : "aplica tudo o que chega", fmt(redelivered), fmt(historyRows), fmt(expectedRows));
        }
        System.out.println("  » Particionar pela chave primária mantém a ordem de cada linha (exemplo 22); em rodízio, ela se perde.");
        System.out.println("  » A entrega é pelo menos uma vez. O LSN é um id natural e crescente: guardar o último aplicado torna o consumidor idempotente.");
    }

    /** O consumidor para; o banco precisa guardar o log que ele ainda não leu. */
    static void scenario6_replicationSlot(Database db) {
        title("Cenário 6 — O consumidor para: o slot de replicação segura o WAL");
        double bytesPerChange = (double) db.walBytes / db.wal().size();
        double rate = 2_000;                                                     // mudanças por segundo
        double perHourGb = bytesPerChange * rate * 3_600 / 1e9;
        System.out.printf("  modelo: %.0f bytes de WAL por mudança (tamanho modelado nesta demo; no Postgres real costuma ser maior) · %s mudanças/s%n", bytesPerChange, fmt((long) rate));
        System.out.printf("  %-30s %8s %8s %8s %8s%n", "consumidor parado há", "1 h", "6 h", "24 h", "3 dias");
        System.out.printf("  %-30s %6.1f GB %5.1f GB %5.1f GB %5.1f GB%n", "WAL retido no disco do banco", perHourGb, perHourGb * 6, perHourGb * 24, perHourGb * 72);
        double diskFree = 200, keep = 50;
        System.out.printf("  com %.0f GB livres, o disco do banco enche em %.1f h e o banco PARA de aceitar escritas%n", diskFree, diskFree / perHourGb);
        System.out.printf("  com max_slot_wal_keep_size = %.0f GB, o slot é invalidado em %.1f h: o banco segue, o consumidor precisa de um snapshot novo%n",
                keep, keep / perHourGb);
        System.out.println("  » Um consumidor de CDC esquecido derruba o banco de produção. Monitore o atraso do slot como se fosse do banco.");
    }

    /** Publicar um evento junto com a escrita: dupla escrita × outbox lida pelo CDC. */
    static void scenario7_outbox() {
        title("Cenário 7 — Outbox via CDC: o evento \"pedido criado\" sem dupla escrita (1.000 pedidos)");
        Random rnd = new Random(7);
        int lostA = 0, phantomB = 0;
        for (int i = 0; i < 1_000; i++) {
            if (rnd.nextDouble() < 0.03) lostA++;          // commit OK, processo cai antes de publicar
            if (rnd.nextDouble() < 0.03) phantomB++;       // publicou, depois o commit falhou (rollback)
        }
        Database db = new Database();
        int committed = 0;
        Random r2 = new Random(77);
        for (int i = 1; i <= 1_000; i++) {
            if (r2.nextDouble() < 0.03) continue;                                   // transação desfeita: nada no log
            db.commit(List.of(new Write(Op.INSERT, i, 100), new Write(Op.INSERT, 1_000_000 + i, 0)), i, i);  // pedido + linha na outbox
            committed++;
        }
        long outboxEvents = db.wal().stream().filter(c -> c.key() > 1_000_000 && c.op() == Op.INSERT).count();
        System.out.printf("  commit e depois publicar no broker: %d eventos perdidos (o processo caiu entre os dois)%n", lostA);
        System.out.printf("  publicar e depois commitar:         %d eventos fantasmas (o commit falhou depois)%n", phantomB);
        System.out.printf("  outbox na mesma transação + CDC:    %d pedidos commitados · %d eventos no log · 0 perdidos · 0 fantasmas%n", committed, outboxEvents);
        System.out.println("  » É o transactional outbox do exemplo 14, sem o job de polling: o CDC lê a tabela outbox do próprio log.");
    }

    // ---------- helpers ----------

    static Map<Integer, Integer> copy(Database db) {
        Map<Integer, Integer> m = new HashMap<>();
        db.rows().forEach((k, r) -> m.put(k, r.price()));
        return m;
    }

    static void apply(Map<Integer, Integer> index, Change c) {
        if (c.op() == Op.DELETE) index.remove(c.key());
        else index.put(c.key(), c.after().price());
    }

    /** [deletes que não chegaram, valores antigos, inserções que faltam] */
    static int[] divergence(Database db, Map<Integer, Integer> index) {
        int ghost = 0, stale = 0, missing = 0;
        for (Map.Entry<Integer, Integer> e : index.entrySet()) {
            Row r = db.rows().get(e.getKey());
            if (r == null) ghost++;
            else if (r.price() != e.getValue()) stale++;
        }
        for (Integer k : db.rows().keySet()) if (!index.containsKey(k)) missing++;
        return new int[]{ghost, stale, missing};
    }

    static int diverged(Database db, Map<Integer, Integer> index) {
        int[] d = divergence(db, index);
        return d[0] + d[1] + d[2];
    }

    static java.util.Set<Integer> union(Map<Integer, Integer> a, Map<Integer, Integer> b) {
        java.util.Set<Integer> s = new java.util.TreeSet<>(a.keySet());
        s.addAll(b.keySet());
        return s;
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
