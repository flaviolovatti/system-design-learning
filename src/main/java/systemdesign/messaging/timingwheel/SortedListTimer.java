package systemdesign.messaging.timingwheel;

import java.util.ArrayList;

/**
 * O jeito ingênuo: uma lista ordenada por prazo. Disparar é barato (o próximo está numa ponta),
 * mas inserir e cancelar custam O(n): achar a posição é rápido (busca binária), só que abrir ou
 * fechar o espaço desloca todos os elementos depois dela.
 *
 * Guardamos em ordem DECRESCENTE, para que o próximo a vencer fique no fim e sair seja O(1).
 * Por isso, um timer novo com o maior prazo de todos (o caso comum: "agora + 30 s") entra na
 * posição 0 e desloca a lista inteira.
 */
final class SortedListTimer implements TimerService {

    private final ArrayList<TimerTask> list = new ArrayList<>();
    private long ops;

    public TimerTask schedule(long id, long deadline, Runnable action) {
        TimerTask t = new TimerTask(id, deadline, action);
        int pos = insertionPoint(deadline);
        ops += list.size() - pos;                  // elementos deslocados para abrir espaço
        list.add(pos, t);
        return t;
    }

    public void cancel(TimerTask t) {
        if (t.cancelled || t.fired) return;
        t.cancelled = true;
        int pos = insertionPoint(t.deadline);      // primeiro com prazo <= o dele
        int i = Math.max(0, pos - 1);
        while (i < list.size() && list.get(i) != t) { i++; ops++; }
        if (i < list.size()) {
            ops += list.size() - i - 1;            // elementos deslocados para fechar o espaço
            list.remove(i);
        }
    }

    public void advanceTo(long now) {
        while (!list.isEmpty()) {
            TimerTask last = list.get(list.size() - 1);
            ops++;
            if (last.deadline > now) break;
            list.remove(list.size() - 1);
            last.fire(now);
        }
    }

    /** Índice onde um prazo entraria mantendo a ordem decrescente (busca binária). */
    private int insertionPoint(long deadline) {
        int lo = 0, hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            ops++;
            if (list.get(mid).deadline > deadline) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    public int size() {
        return list.size();
    }

    public long ops() {
        return ops;
    }

    public String name() {
        return "lista ordenada";
    }
}
