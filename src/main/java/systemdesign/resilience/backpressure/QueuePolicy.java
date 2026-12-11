package systemdesign.resilience.backpressure;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/**
 * O que fazer com uma requisição que chega quando todos os workers estão ocupados.
 *
 * {@code offer} decide na CHEGADA (aceitar na fila ou recusar na hora, um 503 rápido).
 * {@code poll} decide na SAÍDA (qual atender agora, e quais descartar porque já não adianta).
 */
interface QueuePolicy {

    boolean offer(OverloadSim.Req r, double now);

    /** Próxima a atender, ou null. Requisições descartadas vão para {@code onDrop}. */
    OverloadSim.Req poll(double now, Consumer<OverloadSim.Req> onDrop);

    int size();

    String name();

    // ---------------------------------------------------------------------------------------

    /** Fila sem limite, FIFO. O padrão de muitos servidores: nunca recusa, só acumula. */
    final class Unbounded implements QueuePolicy {
        private final ArrayDeque<OverloadSim.Req> q = new ArrayDeque<>();

        public boolean offer(OverloadSim.Req r, double now) {
            q.addLast(r);
            return true;
        }

        public OverloadSim.Req poll(double now, Consumer<OverloadSim.Req> onDrop) {
            return q.pollFirst();
        }

        public int size() {
            return q.size();
        }

        public String name() {
            return "fila ilimitada";
        }
    }

    /**
     * Fila sem limite, mas que conhece o deadline do cliente (propagado na requisição, como o
     * grpc-timeout): na saída, descarta quem já desistiu em vez de gastar CPU com uma resposta que
     * ninguém vai ler.
     */
    final class DeadlineAware implements QueuePolicy {
        private final ArrayDeque<OverloadSim.Req> q = new ArrayDeque<>();

        public boolean offer(OverloadSim.Req r, double now) {
            q.addLast(r);
            return true;
        }

        public OverloadSim.Req poll(double now, Consumer<OverloadSim.Req> onDrop) {
            while (!q.isEmpty()) {
                OverloadSim.Req r = q.pollFirst();
                if (r.deadline > now) return r;
                onDrop.accept(r);                      // o cliente já foi embora
            }
            return null;
        }

        public int size() {
            return q.size();
        }

        public String name() {
            return "ilimitada + deadline";
        }
    }

    /**
     * Fila limitada: passou do limite, recusa na hora. O limite vem da Lei de Little:
     * espera máxima aceitável × vazão = tamanho máximo da fila (100 ms × 400/s = 40).
     */
    final class Bounded implements QueuePolicy {
        private final ArrayDeque<OverloadSim.Req> q = new ArrayDeque<>();
        private final int limit;

        Bounded(int limit) {
            this.limit = limit;
        }

        public boolean offer(OverloadSim.Req r, double now) {
            if (q.size() >= limit) return false;       // 503 rápido: o cliente pode tentar outro servidor
            q.addLast(r);
            return true;
        }

        public OverloadSim.Req poll(double now, Consumer<OverloadSim.Req> onDrop) {
            return q.pollFirst();
        }

        public int size() {
            return q.size();
        }

        public String name() {
            return "limitada (" + limit + ")";
        }
    }

    /**
     * CoDel + LIFO adaptativo, na variante que o Facebook descreve em "Fail at Scale" (2015).
     *
     * CoDel julga a fila pelo TEMPO de espera, não pelo tamanho: se a fila não esvaziou nenhuma vez nos
     * últimos {@code intervalMs}, ela não é uma fila de rajada, é uma fila em pé. Nesse modo:
     *  - quem espera mais que {@code overloadTimeoutMs} é descartado (em vez de {@code normalTimeoutMs});
     *  - a fila vira LIFO: atende primeiro a mais nova, que ainda tem chance de chegar a tempo.
     *    As velhas, que provavelmente já estouraram o timeout do cliente, ficam para trás e expiram.
     */
    final class CoDelLifo implements QueuePolicy {
        private final ArrayDeque<OverloadSim.Req> q = new ArrayDeque<>();
        private final double intervalMs, normalTimeoutMs, overloadTimeoutMs;
        private final int hardLimit;
        private double lastEmpty;

        CoDelLifo(double intervalMs, double normalTimeoutMs, double overloadTimeoutMs, int hardLimit) {
            this.intervalMs = intervalMs;
            this.normalTimeoutMs = normalTimeoutMs;
            this.overloadTimeoutMs = overloadTimeoutMs;
            this.hardLimit = hardLimit;
        }

        boolean overloaded(double now) {
            return !q.isEmpty() && now - lastEmpty > intervalMs;
        }

        public boolean offer(OverloadSim.Req r, double now) {
            if (q.isEmpty()) lastEmpty = now;
            if (q.size() >= hardLimit) return false;
            q.addLast(r);
            return true;
        }

        public OverloadSim.Req poll(double now, Consumer<OverloadSim.Req> onDrop) {
            boolean over = overloaded(now);
            double timeout = over ? overloadTimeoutMs : normalTimeoutMs;
            // descarta as que já esperaram demais (as mais velhas estão no começo)
            while (!q.isEmpty() && now - q.peekFirst().enqueued > timeout) onDrop.accept(q.pollFirst());
            OverloadSim.Req r = over ? q.pollLast() : q.pollFirst();
            if (q.isEmpty()) lastEmpty = now;
            return r;
        }

        public int size() {
            return q.size();
        }

        public String name() {
            return "CoDel + LIFO";
        }
    }

    /**
     * Descarte por criticidade: duas filas. As requisições críticas (finalizar a compra) podem usar a
     * fila inteira; as descartáveis (recomendações) só a metade de baixo. Na saída, críticas primeiro.
     */
    final class ByPriority implements QueuePolicy {
        private final ArrayDeque<OverloadSim.Req> critical = new ArrayDeque<>();
        private final ArrayDeque<OverloadSim.Req> bestEffort = new ArrayDeque<>();
        private final int limit;

        ByPriority(int limit) {
            this.limit = limit;
        }

        public boolean offer(OverloadSim.Req r, double now) {
            int size = size();
            if (r.critical ? size >= limit : size >= limit / 2) return false;
            (r.critical ? critical : bestEffort).addLast(r);
            return true;
        }

        public OverloadSim.Req poll(double now, Consumer<OverloadSim.Req> onDrop) {
            return !critical.isEmpty() ? critical.pollFirst() : bestEffort.pollFirst();
        }

        public int size() {
            return critical.size() + bestEffort.size();
        }

        public String name() {
            return "por criticidade (" + limit + ")";
        }
    }
}
