package systemdesign.traffic.loadbalancer;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * O load balancer: junta o pool de backends, a estratégia de escolha e o health check.
 *
 * Fluxo de uma requisição:
 *   1. acquire():  filtra os saudáveis (OutlierDetector) → estratégia escolhe → active++
 *   2. o chamador envia a requisição ao backend escolhido
 *   3. lease.release(sucesso): active−− e informa o resultado ao OutlierDetector
 *
 * O "lease" (empréstimo) garante que todo active++ tem exatamente um active−−. Esquecer
 * de decrementar faria least connections achar que o backend está eternamente ocupado.
 */
public final class LoadBalancer {

    private final List<Backend> backends;
    private final Strategy strategy;
    private final OutlierDetector detector;   // pode ser null: sem health check

    public LoadBalancer(List<Backend> backends, Strategy strategy, OutlierDetector detector) {
        if (backends.isEmpty()) throw new IllegalArgumentException("pool vazio");
        this.backends = List.copyOf(backends);
        this.strategy = strategy;
        this.detector = detector;
    }

    public Lease acquire() {
        List<Backend> candidates = detector == null ? backends : detector.available(backends);
        Backend chosen = strategy.choose(candidates);
        chosen.incrementActive();
        return new Lease(chosen);
    }

    public String strategyName() {
        return strategy.name();
    }

    public final class Lease {
        private final Backend backend;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(Backend backend) {
            this.backend = backend;
        }

        public Backend backend() {
            return backend;
        }

        public void release(boolean success) {
            if (!released.compareAndSet(false, true)) return;   // idempotente
            backend.decrementActive();
            if (detector != null) detector.record(backend, success, backends.size());
        }
    }
}
