package systemdesign.storage.aries;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Um banco de páginas mínimo: disco, log e buffer pool em memória, com "crash" que apaga tudo o
 * que é volátil.
 *
 * <p>Estável (sobrevive ao crash): as páginas no disco com seus pageLSN, o prefixo do log até
 * {@code flushedLsn} e o registro mestre que aponta para o último checkpoint completo.
 * Volátil: o buffer pool, a tabela de páginas sujas (DPT) e a de transações ativas (ATT).
 *
 * <p>Duas escolhas de política mudam o que a recuperação precisa fazer:
 * <ul>
 *   <li><b>steal</b>: o buffer pode escrever no disco uma página com mudança ainda não
 *       confirmada. Sem steal, ela fica presa na memória até o commit.</li>
 *   <li><b>force</b>: o commit só volta depois que todas as páginas da transação estão no disco.
 *       Sem force, basta o log estar no disco.</li>
 * </ul>
 */
final class Db {

    static final int SLOTS = 4;
    static final int INITIAL = 1000;

    final boolean steal;
    final boolean force;
    final boolean walRule;
    final int capacity;
    final int pages;

    // ---------- estável ----------
    final int[][] disk;
    final long[] diskLsn;
    final List<Rec> log;
    long flushedLsn;
    long master;

    // ---------- volátil ----------
    final LinkedHashMap<Integer, Frame> pool = new LinkedHashMap<>(16, 0.75f, true);
    final Map<Integer, Long> dpt = new TreeMap<>();
    final Map<Integer, Long> att = new TreeMap<>();
    final Map<Integer, Set<Integer>> txPages = new TreeMap<>();

    // ---------- contadores ----------
    long pageWrites;
    long commitPageWrites;
    long logForces;
    long blockedEvictions;
    int peakPool;

    static final class Frame {
        final int[] v;
        long pageLsn;
        boolean dirty;

        Frame(int[] v, long pageLsn) {
            this.v = v;
            this.pageLsn = pageLsn;
        }
    }

    Db(int pages, int capacity, boolean steal, boolean force, boolean walRule) {
        this.pages = pages;
        this.capacity = capacity;
        this.steal = steal;
        this.force = force;
        this.walRule = walRule;
        this.disk = new int[pages][SLOTS];
        for (int[] p : disk) {
            Arrays.fill(p, INITIAL);
        }
        this.diskLsn = new long[pages];
        this.log = new ArrayList<>();
    }

    /** O que sobra depois de um crash: disco, log até flushedLsn e o registro mestre. */
    private Db(Db before) {
        this.pages = before.pages;
        this.capacity = before.capacity;
        this.steal = before.steal;
        this.force = before.force;
        this.walRule = before.walRule;
        this.disk = new int[pages][];
        for (int p = 0; p < pages; p++) {
            disk[p] = before.disk[p].clone();
        }
        this.diskLsn = before.diskLsn.clone();
        this.log = new ArrayList<>(before.log.subList(0, (int) before.flushedLsn));
        this.flushedLsn = before.flushedLsn;
        this.master = before.master;
    }

    Db crash() {
        return new Db(this);
    }

    Rec rec(long lsn) {
        return log.get((int) lsn - 1);
    }

    long lastLsn() {
        return log.size();
    }

    // ---------- log ----------

    Rec append(long prev, int tx, Rec.Kind kind, int page, int slot, int delta, long undoNext,
               Map<Integer, Long> att, Map<Integer, Long> dpt) {
        Rec r = new Rec(log.size() + 1L, prev, tx, kind, page, slot, delta, undoNext, att, dpt);
        log.add(r);
        return r;
    }

    /** Garante o log no disco até {@code lsn}. Um fsync leva junto todo o rabo pendente. */
    void flushTo(long lsn) {
        if (lsn > flushedLsn) {
            flushedLsn = log.size();
            logForces++;
        }
    }

    // ---------- buffer pool ----------

    Frame fetch(int p) {
        Frame f = pool.get(p);
        if (f != null) {
            return f;
        }
        makeRoom();
        f = new Frame(disk[p].clone(), diskLsn[p]);
        pool.put(p, f);
        peakPool = Math.max(peakPool, pool.size());
        return f;
    }

    boolean inPool(int p) {
        return pool.containsKey(p);
    }

    private boolean hasUncommitted(int p) {
        for (Set<Integer> s : txPages.values()) {
            if (s.contains(p)) {
                return true;
            }
        }
        return false;
    }

    private void makeRoom() {
        while (pool.size() >= capacity) {
            Integer victim = null;
            for (Map.Entry<Integer, Frame> e : pool.entrySet()) {
                Frame f = e.getValue();
                if (!f.dirty || steal || !hasUncommitted(e.getKey())) {
                    victim = e.getKey();
                    break;
                }
            }
            if (victim == null) {
                // no-steal: todas as páginas estão presas por transações abertas
                blockedEvictions++;
                return;
            }
            Frame f = pool.get(victim);
            if (f.dirty) {
                writePage(victim, f);
            }
            pool.remove(victim);
        }
    }

    /** Escreve a página no disco. A regra WAL: antes, o log precisa estar no disco até o pageLSN. */
    void writePage(int p, Frame f) {
        if (walRule) {
            flushTo(f.pageLsn);
        }
        disk[p] = f.v.clone();
        diskLsn[p] = f.pageLsn;
        f.dirty = false;
        dpt.remove(p);
        pageWrites++;
    }

    void markDirty(int p, Frame f, long lsn) {
        if (!f.dirty) {
            f.dirty = true;
            dpt.put(p, lsn); // recLSN: o primeiro registro que sujou a página desde a última escrita
        }
    }

    /** Escritor de fundo: grava até {@code k} páginas sujas, as de recLSN mais antigo primeiro. */
    int flushOldest(int k) {
        int done = 0;
        List<Map.Entry<Integer, Long>> order = new ArrayList<>(dpt.entrySet());
        order.sort(Map.Entry.<Integer, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()));
        for (Map.Entry<Integer, Long> e : order) {
            if (done == k) {
                break;
            }
            int p = e.getKey();
            if (!steal && hasUncommitted(p)) {
                continue;
            }
            writePage(p, pool.get(p));
            done++;
        }
        return done;
    }

    int flushAll() {
        int n = 0;
        for (Map.Entry<Integer, Frame> e : pool.entrySet()) {
            if (e.getValue().dirty) {
                writePage(e.getKey(), e.getValue());
                n++;
            }
        }
        return n;
    }

    /** Valor atual de uma posição: o do buffer se a página estiver lá, senão o do disco. */
    int value(int p, int s) {
        Frame f = pool.get(p);
        return f != null ? f.v[s] : disk[p][s];
    }

    // ---------- operações ----------

    void update(int tx, int p, int s, int delta) {
        Frame f = fetch(p);
        Rec r = append(att.getOrDefault(tx, 0L), tx, Rec.Kind.UPDATE, p, s, delta, 0, null, null);
        att.put(tx, r.lsn());
        f.v[s] += delta;
        f.pageLsn = r.lsn();
        markDirty(p, f, r.lsn());
        txPages.computeIfAbsent(tx, k -> new HashSet<>()).add(p);
    }

    void commit(int tx) {
        Rec c = append(att.getOrDefault(tx, 0L), tx, Rec.Kind.COMMIT, -1, -1, 0, 0, null, null);
        flushTo(c.lsn()); // force-at-commit do LOG: sem isso o commit não é durável
        finish(tx, c.lsn());
    }

    void abort(int tx) {
        Rec a = append(att.getOrDefault(tx, 0L), tx, Rec.Kind.ABORT, -1, -1, 0, 0, null, null);
        att.put(tx, a.lsn());
        long next = a.prevLsn();
        while (next != 0) {
            Rec r = rec(next);
            if (r.kind() == Rec.Kind.UPDATE) {
                Rec clr = compensate(r, att.get(tx));
                att.put(tx, clr.lsn());
            }
            next = r.prevLsn();
        }
        finish(tx, att.get(tx));
    }

    private void finish(int tx, long last) {
        Set<Integer> touched = txPages.remove(tx);
        if (force && touched != null) {
            // force: o commit só termina com as páginas no disco (premissa do modelo: de uma vez)
            for (int p : touched.stream().sorted().toList()) {
                Frame f = pool.get(p);
                if (f != null && f.dirty) {
                    writePage(p, f);
                    commitPageWrites++;
                }
            }
        }
        append(last, tx, Rec.Kind.END, -1, -1, 0, 0, null, null);
        att.remove(tx);
    }

    /** Desfaz um UPDATE escrevendo um CLR: o desfazer também vai para o log, e nunca é desfeito. */
    Rec compensate(Rec r, long prev) {
        Frame f = fetch(r.page());
        Rec clr = append(prev, r.tx(), Rec.Kind.CLR, r.page(), r.slot(), -r.delta(), r.prevLsn(), null, null);
        f.v[r.slot()] -= r.delta();
        f.pageLsn = clr.lsn();
        markDirty(r.page(), f, clr.lsn());
        return clr;
    }

    /** Checkpoint fuzzy: não para nada nem escreve páginas, só grava ATT e DPT no log. */
    void checkpoint() {
        Rec b = append(0, 0, Rec.Kind.CKPT_BEGIN, -1, -1, 0, 0, null, null);
        Rec e = append(0, 0, Rec.Kind.CKPT_END, -1, -1, 0, 0, new TreeMap<>(att), new TreeMap<>(dpt));
        flushTo(e.lsn());
        master = b.lsn();
    }

    /** Checkpoint "consistente": escreve todas as páginas sujas antes (o sistema para enquanto isso). */
    int consistentCheckpoint() {
        int n = flushAll();
        checkpoint();
        return n;
    }

    long logBytes() {
        long b = 0;
        for (Rec r : log) {
            b += r.bytes();
        }
        return b;
    }
}
