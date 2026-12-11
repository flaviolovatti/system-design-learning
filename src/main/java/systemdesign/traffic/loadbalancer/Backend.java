package systemdesign.traffic.loadbalancer;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Um servidor atrás do load balancer, do ponto de vista do LB.
 *
 * O LB não enxerga CPU nem fila interna do servidor. O sinal de carga mais barato e
 * confiável que ele tem é o que ele mesmo controla: quantas requisições enviou para
 * este backend e ainda não voltaram ({@code active}, "conexões ativas").
 */
public final class Backend {

    private final String id;
    private final int weight;
    private final AtomicInteger active = new AtomicInteger();

    public Backend(String id, int weight) {
        if (weight <= 0) throw new IllegalArgumentException("peso deve ser > 0");
        this.id = id;
        this.weight = weight;
    }

    public Backend(String id) {
        this(id, 1);
    }

    public String id() {
        return id;
    }

    public int weight() {
        return weight;
    }

    /** Requisições em andamento neste backend (enviadas e ainda sem resposta). */
    public int active() {
        return active.get();
    }

    void incrementActive() {
        active.incrementAndGet();
    }

    void decrementActive() {
        active.decrementAndGet();
    }

    @Override
    public String toString() {
        return id;
    }
}
