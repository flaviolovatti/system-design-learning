package systemdesign.storage.backup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Como cada estratégia guarda as cópias e o que consegue restaurar depois de um desastre.
 *
 *  - Cópias completas: o estado inteiro numa hora fixa (aqui, 00:00 de cada dia).
 *  - Arquivamento contínuo do WAL: o log é cortado em segmentos (aqui, de 60 s) e cada segmento
 *    fechado é copiado para o armazenamento de backup. Uma restauração parte da última cópia
 *    completa antes do instante desejado e reaplica o log até ele (PITR).
 *
 * O que sobra depois do desastre depende de ONDE as cópias estão: no mesmo bucket da região, em
 * outra região, ou numa cópia imutável que nem um administrador consegue apagar antes do prazo.
 */
final class Restorer {

    /** Onde uma cópia mora. */
    enum Where { SAME_REGION, OTHER_REGION, IMMUTABLE }

    record Snapshot(long t, Map<Integer, String> state, Where where) {
    }

    /** O que uma estratégia faz: cópia diária (e onde), WAL contínuo (e onde), réplica. */
    record Policy(String name, boolean replica, Where fullWhere, Where walWhere, long walSegment, int retentionDays) {
        boolean hasFull() {
            return fullWhere != null;
        }

        boolean hasWal() {
            return walWhere != null;
        }
    }

    /** Resultado de uma restauração: até que instante os dados voltaram, e o estado. */
    record Result(boolean ok, long restoredUntil, Map<Integer, String> state, String how) {
    }

    final List<Snapshot> snapshots = new ArrayList<>();
    final Policy policy;
    final History history;

    /** Tira as cópias completas de 00:00 de cada dia, de {@code fromDay} até {@code toDay}. */
    Restorer(History h, Policy p, int fromDay, int toDay) {
        this.history = h;
        this.policy = p;
        if (!p.hasFull()) return;
        Map<Integer, String> s = new HashMap<>();
        int idx = 0;
        for (int d = fromDay; d <= toDay; d++) {
            long cut = d * History.DAY;
            while (idx < h.wal.size() && h.wal.get(idx).t() <= cut) History.apply(s, h.wal.get(idx++));
            snapshots.add(new Snapshot(cut, new HashMap<>(s), p.fullWhere()));
        }
    }

    /**
     * Restaura para o mais perto possível de {@code target}, depois de um desastre em {@code disaster}
     * que destruiu as cópias dos lugares em {@code lost}.
     */
    Result restore(long disaster, long target, List<Where> lost) {
        long oldestKept = disaster - policy.retentionDays() * History.DAY;
        Snapshot base = null;
        for (Snapshot s : snapshots) {
            if (s.t() > target || s.t() < oldestKept || lost.contains(s.where())) continue;
            if (base == null || s.t() > base.t()) base = s;
        }
        boolean walOk = policy.hasWal() && !lost.contains(policy.walWhere());
        if (base == null && !walOk) return new Result(false, -1, Map.of(), "nenhuma cópia sobreviveu");
        if (base == null) return new Result(false, -1, Map.of(), "WAL sem cópia completa para começar");
        Map<Integer, String> s = new HashMap<>(base.state());
        long until = base.t();
        if (walOk) {
            long archived = (disaster / policy.walSegment()) * policy.walSegment();   // só segmentos já fechados
            long stop = Math.min(target, archived);
            for (History.Rec r : history.wal) {
                if (r.t() <= base.t()) continue;
                if (r.t() > stop) break;
                History.apply(s, r);
            }
            until = stop;
        }
        return new Result(true, until, s, walOk ? "cópia de " + History.clock(base.t()) + " + WAL até " + History.clock(until)
                : "cópia de " + History.clock(base.t()));
    }
}
