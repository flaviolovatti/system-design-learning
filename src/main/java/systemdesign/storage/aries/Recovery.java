package systemdesign.storage.aries;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Recuperação ARIES em três fases sobre o que sobrou de um {@link Db} depois do crash.
 *
 * <ol>
 *   <li><b>Análise</b>: lê o log a partir do último checkpoint e reconstrói a tabela de transações
 *       (ATT) e a de páginas sujas (DPT) do instante do crash.</li>
 *   <li><b>Redo</b>: "repete a história" a partir do menor recLSN da DPT, inclusive o que as
 *       perdedoras fizeram. Pula o que a DPT ou o pageLSN mostram que já está no disco.</li>
 *   <li><b>Undo</b>: desfaz as perdedoras do LSN maior para o menor, escrevendo um CLR para cada
 *       mudança desfeita. Um CLR nunca é desfeito; o undoNext dele diz onde continuar.</li>
 * </ol>
 *
 * <p>As flags desligam pedaços para mostrar o que quebra: sem redo, sem undo, redo sem olhar o
 * pageLSN, undo sem CLR, e um crash no meio do undo.
 */
final class Recovery {

    static final class Crash extends RuntimeException {
        Crash() {
            super(null, null, false, false);
        }
    }

    final Db db;
    boolean doRedo = true;
    boolean doUndo = true;
    boolean checkPageLsn = true;
    boolean writeClr = true;
    int crashAfterClrs = -1;
    boolean verbose;
    final List<String> trace = new ArrayList<>();

    final Map<Integer, Long> att = new TreeMap<>();
    final Map<Integer, Long> dpt = new TreeMap<>();
    final TreeSet<Integer> committed = new TreeSet<>();
    final TreeSet<Integer> losers = new TreeSet<>();

    long analysisStart;
    long analysisScanned;
    long redoStart;
    long redoScanned;
    long redoApplied;
    long skipDpt;
    long skipPageLsn;
    long redoFetched;
    long clrs;
    long undoSkippedNotOnDisk;
    long winnersEnded;

    Recovery(Db db) {
        this.db = db;
    }

    void run() {
        analysis();
        if (doRedo) {
            redo();
        }
        if (doUndo) {
            undo();
        }
    }

    void analysis() {
        long start = 1;
        if (db.master > 0) {
            Rec end = db.rec(db.master + 1);
            att.putAll(end.att());
            dpt.putAll(end.dpt());
            start = db.master;
        }
        analysisStart = start;
        long last = db.lastLsn();
        for (long lsn = start; lsn <= last; lsn++) {
            Rec r = db.rec(lsn);
            analysisScanned++;
            switch (r.kind()) {
                case UPDATE, CLR -> {
                    att.put(r.tx(), lsn);
                    dpt.putIfAbsent(r.page(), lsn);
                }
                case COMMIT -> {
                    att.put(r.tx(), lsn);
                    committed.add(r.tx());
                }
                case ABORT -> att.put(r.tx(), lsn);
                case END -> {
                    att.remove(r.tx());
                    committed.remove(r.tx());
                }
                default -> {
                }
            }
        }
        // vencedoras que confirmaram mas não chegaram a escrever END: só falta o END
        for (int tx : new ArrayList<>(att.keySet())) {
            if (committed.contains(tx)) {
                db.append(att.get(tx), tx, Rec.Kind.END, -1, -1, 0, 0, null, null);
                att.remove(tx);
                winnersEnded++;
            } else {
                losers.add(tx);
            }
        }
        if (verbose) {
            trace.add("análise: lê do LSN " + start + " ao " + last + " (" + analysisScanned + " registros)");
            trace.add("  ATT (perdedoras → último LSN) = " + att);
            trace.add("  DPT (página → recLSN)          = " + dpt);
        }
    }

    void redo() {
        if (dpt.isEmpty() && checkPageLsn) {
            return;
        }
        // sem undo (esquema só-redo), só as confirmadas podem ser refeitas: não há como tirar as outras depois
        java.util.Set<Integer> winners = new java.util.HashSet<>();
        if (!doUndo) {
            for (Rec r : db.log) {
                if (r.kind() == Rec.Kind.COMMIT) {
                    winners.add(r.tx());
                }
            }
        }
        redoStart = checkPageLsn ? dpt.values().stream().min(Long::compare).orElse(1L) : 1;
        long last = db.lastLsn();
        if (verbose) {
            trace.add("redo: começa no menor recLSN = " + redoStart);
        }
        for (long lsn = redoStart; lsn <= last; lsn++) {
            Rec r = db.rec(lsn);
            if (!r.redoable()) {
                continue;
            }
            redoScanned++;
            if (!doUndo && !winners.contains(r.tx())) {
                continue;
            }
            if (checkPageLsn) {
                Long rec = dpt.get(r.page());
                if (rec == null || lsn < rec) {
                    skipDpt++;
                    if (verbose) {
                        trace.add(String.format("  %3d  P%d  pula: %s", lsn, r.page(),
                                rec == null ? "página fora da DPT (já está no disco)" : "LSN < recLSN " + rec));
                    }
                    continue;
                }
            }
            boolean wasIn = db.inPool(r.page());
            Db.Frame f = db.fetch(r.page());
            if (!wasIn) {
                redoFetched++;
            }
            if (checkPageLsn && f.pageLsn >= lsn) {
                skipPageLsn++;
                if (verbose) {
                    trace.add(String.format("  %3d  P%d  pula: pageLSN do disco = %d ≥ %d", lsn, r.page(), f.pageLsn, lsn));
                }
                continue;
            }
            f.v[r.slot()] += r.delta();
            f.pageLsn = Math.max(f.pageLsn, lsn);
            db.markDirty(r.page(), f, lsn);
            redoApplied++;
            if (verbose) {
                trace.add(String.format("  %3d  P%d  reaplica %+d em s%d (T%d)", lsn, r.page(), r.delta(), r.slot(), r.tx()));
            }
        }
    }

    void undo() {
        TreeSet<Long> toUndo = new TreeSet<>();
        for (int tx : losers) {
            toUndo.add(att.get(tx));
        }
        while (!toUndo.isEmpty()) {
            long lsn = toUndo.pollLast();
            Rec r = db.rec(lsn);
            long next;
            switch (r.kind()) {
                case UPDATE -> {
                    boolean onPage = true;
                    if (!doRedo) {
                        // sem redo, a página veio do disco: só desfaz o que chegou lá
                        onPage = db.fetch(r.page()).pageLsn >= lsn;
                    }
                    if (!onPage) {
                        undoSkippedNotOnDisk++;
                    } else if (writeClr) {
                        Rec clr = db.compensate(r, att.get(r.tx()));
                        att.put(r.tx(), clr.lsn());
                        clrs++;
                        if (verbose) {
                            trace.add(String.format("  desfaz %3d (T%d P%d.s%d %+d) → CLR %d, undoNext=%d",
                                    lsn, r.tx(), r.page(), r.slot(), r.delta(), clr.lsn(), r.prevLsn()));
                        }
                    } else {
                        Db.Frame f = db.fetch(r.page());
                        f.v[r.slot()] -= r.delta();
                        if (!f.dirty) {
                            f.dirty = true;
                            db.dpt.put(r.page(), f.pageLsn);
                        }
                        clrs++;
                    }
                    if (clrs == crashAfterClrs) {
                        // o escritor de fundo grava tudo e a máquina cai no meio do undo
                        db.flushTo(db.lastLsn());
                        db.flushAll();
                        throw new Crash();
                    }
                    next = r.prevLsn();
                }
                case CLR -> {
                    next = r.undoNext();
                    if (verbose) {
                        trace.add(String.format("  CLR %3d de T%d: já compensado, segue para undoNext=%d", lsn, r.tx(), next));
                    }
                }
                default -> next = r.prevLsn();
            }
            if (next == 0) {
                db.append(att.get(r.tx()), r.tx(), Rec.Kind.END, -1, -1, 0, 0, null, null);
                att.remove(r.tx());
            } else {
                toUndo.add(next);
            }
        }
    }
}
