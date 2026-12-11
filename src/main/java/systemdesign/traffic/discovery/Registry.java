package systemdesign.traffic.discovery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Registro de serviços (como Consul, etcd + Kubernetes Endpoints, Eureka).
 *
 *  - register: a instância se anuncia quando está pronta (não no boot do processo, e sim quando passa no readiness).
 *  - heartbeat: renova um lease. Se a instância some sem avisar (crash, máquina perdida), o lease expira depois de
 *    {@code ttlMs} e ela sai da lista. Até lá, o registro continua anunciando uma instância morta.
 *  - deregister: saída graciosa. A instância avisa antes de desligar, e a remoção é imediata.
 *
 * O registro não empurra nada para ninguém aqui: os clientes perguntam (polling). A versão sobe a cada mudança,
 * para o cliente saber se a lista mudou.
 */
final class Registry {

    private record Lease(Instance instance, double expiresAt) {
    }

    private final Sim sim;
    final double ttlMs;
    private final Map<Integer, Lease> leases = new LinkedHashMap<>();
    long version;
    long expirations;
    /** Desligado = "self-preservation" do Eureka: quando muitos heartbeats somem de uma vez, para de expirar leases. */
    boolean expirationEnabled = true;

    Registry(Sim sim, double ttlMs) {
        this.sim = sim;
        this.ttlMs = ttlMs;
    }

    void register(Instance i) {
        leases.put(i.id, new Lease(i, sim.now + ttlMs));
        version++;
    }

    void heartbeat(Instance i) {
        if (leases.containsKey(i.id)) leases.put(i.id, new Lease(i, sim.now + ttlMs));
    }

    void deregister(Instance i) {
        if (leases.remove(i.id) != null) version++;
    }

    /** Lista anunciada agora (já sem os leases vencidos). */
    List<Instance> endpoints() {
        if (expirationEnabled && leases.values().removeIf(l -> l.expiresAt() < sim.now)) {
            expirations++;
            version++;
        }
        List<Instance> out = new ArrayList<>();
        for (Lease l : leases.values()) out.add(l.instance());
        return out;
    }

    /** Liga o heartbeat da instância: a cada {@code periodMs}, enquanto o processo estiver no ar. */
    void startHeartbeats(Instance i, double periodMs) {
        sim.after(periodMs, new Runnable() {
            public void run() {
                if (!i.up) return;                 // morreu: o lease vai expirar sozinho
                heartbeat(i);
                sim.after(periodMs, this);
            }
        });
    }
}
