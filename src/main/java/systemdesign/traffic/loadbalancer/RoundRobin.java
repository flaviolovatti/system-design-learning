package systemdesign.traffic.loadbalancer;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ROUND ROBIN: A, B, C, A, B, C, ...
 *
 * Simples, sem estado por backend e perfeitamente justo em NÚMERO de requisições.
 * Problema: ignora a carga real. Se um backend fica lento (GC, disco, vizinho barulhento
 * na mesma máquina), ele continua recebendo 1/N do tráfego e a fila dele explode.
 *
 * Thread-safe com um único AtomicLong: getAndIncrement é atômico, então 8 threads
 * nunca pegam o mesmo índice. floorMod evita índice negativo no overflow do contador.
 */
public final class RoundRobin implements Strategy {

    private final AtomicLong next = new AtomicLong();

    @Override
    public Backend choose(List<Backend> candidates) {
        return candidates.get((int) Math.floorMod(next.getAndIncrement(), (long) candidates.size()));
    }

    @Override
    public String name() {
        return "Round robin";
    }
}
