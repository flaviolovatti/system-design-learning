package systemdesign.storage.aries;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Carga de transferências entre contas, gerada com semente fixa.
 *
 * <p>Cada transação tira um valor de uma conta e põe em outra (duas páginas diferentes), e no fim
 * confirma ou aborta. Várias ficam abertas ao mesmo tempo e se intercalam. Para que uma página
 * nunca tenha mudanças de duas transações abertas, cada uma trava as duas páginas antes de
 * começar (2PL conservador por página); assim o no-steal e o force têm significado limpo.
 *
 * <p>O oráculo é independente do banco: soma ao saldo inicial só o que cada transação confirmada
 * fez. Depois de qualquer crash e recuperação, o banco tem de bater com ele posição a posição.
 */
final class Workload {

    enum T { UPD, COMMIT, ABORT, CKPT, FLUSH }

    record Op(T t, int tx, int page, int slot, int delta) {
    }

    final List<Op> ops = new ArrayList<>();
    final int pages;

    private Workload(int pages) {
        this.pages = pages;
    }

    /**
     * @param hotPages páginas quentes (0..hotPages-1); {@code hotShare}% das transferências saem de uma delas
     */
    static Workload generate(long seed, int nTx, int pages, int conc, int abortPct,
                             int ckptEvery, int flushEvery, int hotPages, int hotShare) {
        Workload w = new Workload(pages);
        Random rnd = new Random(seed);
        record Tx(int id, int[] p, int[] s, int amt, boolean abort) {
        }
        List<Tx> active = new ArrayList<>();
        Map<Integer, Integer> step = new HashMap<>();
        Set<Integer> locked = new HashSet<>();
        int started = 0;
        int nextId = 1;
        int sinceCkpt = 0;
        int sinceFlush = 0;
        while (started < nTx || !active.isEmpty()) {
            boolean start = started < nTx && (active.size() < conc) && (active.isEmpty() || rnd.nextInt(3) == 0);
            if (start) {
                int a;
                int b;
                int guard = 0;
                do {
                    a = hotPages > 0 && rnd.nextInt(100) < hotShare ? rnd.nextInt(hotPages) : rnd.nextInt(pages);
                    b = rnd.nextInt(pages);
                    guard++;
                } while ((a == b || locked.contains(a) || locked.contains(b)) && guard < 1000);
                if (a == b || locked.contains(a) || locked.contains(b)) {
                    start = false;
                } else {
                    Tx t = new Tx(nextId++, new int[] {a, b}, new int[] {rnd.nextInt(Db.SLOTS), rnd.nextInt(Db.SLOTS)},
                            1 + rnd.nextInt(100), rnd.nextInt(100) < abortPct);
                    active.add(t);
                    step.put(t.id, 0);
                    locked.add(a);
                    locked.add(b);
                    started++;
                }
            }
            if (!start) {
                Tx t = active.get(rnd.nextInt(active.size()));
                int k = step.get(t.id);
                if (k < 2) {
                    w.ops.add(new Op(T.UPD, t.id, t.p[k], t.s[k], k == 0 ? -t.amt : t.amt));
                    step.put(t.id, k + 1);
                } else {
                    w.ops.add(new Op(t.abort ? T.ABORT : T.COMMIT, t.id, -1, -1, 0));
                    active.remove(t);
                    locked.remove(t.p[0]);
                    locked.remove(t.p[1]);
                }
                if (ckptEvery > 0 && ++sinceCkpt == ckptEvery) {
                    w.ops.add(new Op(T.CKPT, 0, -1, -1, 0));
                    sinceCkpt = 0;
                }
                if (flushEvery > 0 && ++sinceFlush == flushEvery) {
                    w.ops.add(new Op(T.FLUSH, 0, -1, -1, 0));
                    sinceFlush = 0;
                }
            }
        }
        return w;
    }

    /** Roda as primeiras {@code n} operações no banco. {@code consistent} troca o checkpoint fuzzy pelo que para tudo. */
    long[] run(Db db, int n, boolean consistent, int flushBatch) {
        long ckptPagesTotal = 0;
        long ckptPagesMax = 0;
        long ckpts = 0;
        for (int i = 0; i < n; i++) {
            Op o = ops.get(i);
            switch (o.t) {
                case UPD -> db.update(o.tx, o.page, o.slot, o.delta);
                case COMMIT -> db.commit(o.tx);
                case ABORT -> db.abort(o.tx);
                case CKPT -> {
                    if (consistent) {
                        int k = db.consistentCheckpoint();
                        ckptPagesTotal += k;
                        ckptPagesMax = Math.max(ckptPagesMax, k);
                    } else {
                        db.checkpoint();
                    }
                    ckpts++;
                }
                case FLUSH -> db.flushOldest(flushBatch);
            }
        }
        return new long[] {ckpts, ckptPagesTotal, ckptPagesMax};
    }

    /** Estado esperado depois das {@code n} primeiras operações: só o que foi confirmado. */
    int[][] oracle(int n) {
        int[][] s = new int[pages][Db.SLOTS];
        for (int[] p : s) {
            java.util.Arrays.fill(p, Db.INITIAL);
        }
        Map<Integer, List<Op>> pending = new HashMap<>();
        for (int i = 0; i < n; i++) {
            Op o = ops.get(i);
            switch (o.t) {
                case UPD -> pending.computeIfAbsent(o.tx, k -> new ArrayList<>()).add(o);
                case COMMIT -> {
                    for (Op u : pending.getOrDefault(o.tx, List.of())) {
                        s[u.page][u.slot] += u.delta;
                    }
                    pending.remove(o.tx);
                }
                case ABORT -> pending.remove(o.tx);
                default -> {
                }
            }
        }
        return s;
    }

    /** Quantas posições do banco diferem do esperado. */
    static int wrong(Db db, int[][] expected) {
        int bad = 0;
        for (int p = 0; p < expected.length; p++) {
            for (int s = 0; s < Db.SLOTS; s++) {
                if (db.value(p, s) != expected[p][s]) {
                    bad++;
                }
            }
        }
        return bad;
    }

    long updates() {
        return ops.stream().filter(o -> o.t == T.UPD).count();
    }

    long count(T t) {
        return ops.stream().filter(o -> o.t == t).count();
    }
}
