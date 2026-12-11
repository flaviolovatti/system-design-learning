package systemdesign.messaging.timingwheel;

/**
 * Heap binário de mínimo pelo prazo: o que java.util.concurrent.ScheduledThreadPoolExecutor e
 * DelayQueue usam. Inserir e tirar o próximo custam O(log n) comparações.
 *
 * Cancelar tem duas variantes:
 *  - EAGER: cada timer sabe sua posição no heap ({@code heapIndex}), então sai em O(log n).
 *    (O ScheduledThreadPoolExecutor só faz isso com setRemoveOnCancelPolicy(true).)
 *  - LAZY: só marca como cancelado; o timer continua ocupando o heap até o prazo chegar e ser
 *    descartado. Barato na hora, mas a memória guarda o "lixo" de todos os timeouts cancelados.
 */
final class HeapTimer implements TimerService {

    private TimerTask[] a = new TimerTask[64];
    private int n;
    private long ops;
    private final boolean lazyCancel;

    HeapTimer(boolean lazyCancel) {
        this.lazyCancel = lazyCancel;
    }

    public TimerTask schedule(long id, long deadline, Runnable action) {
        TimerTask t = new TimerTask(id, deadline, action);
        if (n == a.length) a = java.util.Arrays.copyOf(a, n * 2);
        a[n] = t;
        t.heapIndex = n;
        siftUp(n++);
        return t;
    }

    public void cancel(TimerTask t) {
        if (t.cancelled || t.fired) return;
        t.cancelled = true;
        if (!lazyCancel) removeAt(t.heapIndex);
    }

    public void advanceTo(long now) {
        while (n > 0) {
            ops++;
            if (a[0].deadline > now) break;
            TimerTask t = a[0];
            removeAt(0);
            if (!t.cancelled) t.fire(now);     // lazy: cancelados só saem aqui
        }
    }

    private void removeAt(int i) {
        TimerTask removed = a[i];
        n--;
        if (i != n) {
            a[i] = a[n];
            a[i].heapIndex = i;
            a[n] = null;
            siftDown(i);
            siftUp(i);
        } else {
            a[n] = null;
        }
        removed.heapIndex = -1;
    }

    private void siftUp(int i) {
        while (i > 0) {
            int p = (i - 1) >>> 1;
            if (!less(i, p)) break;
            swap(i, p);
            i = p;
        }
    }

    private void siftDown(int i) {
        while (true) {
            int l = 2 * i + 1, r = l + 1, m = i;
            if (l < n && less(l, m)) m = l;
            if (r < n && less(r, m)) m = r;
            if (m == i) return;
            swap(i, m);
            i = m;
        }
    }

    private boolean less(int i, int j) {
        ops++;
        return a[i].deadline < a[j].deadline;
    }

    private void swap(int i, int j) {
        TimerTask x = a[i];
        a[i] = a[j];
        a[j] = x;
        a[i].heapIndex = i;
        a[j].heapIndex = j;
    }

    public int size() {
        return n;
    }

    public long ops() {
        return ops;
    }

    public String name() {
        return lazyCancel ? "heap (cancelar marcando)" : "heap (cancelar removendo)";
    }
}
