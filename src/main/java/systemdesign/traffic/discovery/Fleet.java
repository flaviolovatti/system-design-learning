package systemdesign.traffic.discovery;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Um serviço com várias instâncias e muitos clientes, cada cliente com a SUA visão da lista de endpoints.
 *
 * A visão de cada cliente vem de uma fonte:
 *  - STATIC: a lista de IPs do arquivo de configuração, lida uma vez no boot;
 *  - REGISTRY: o cliente pergunta ao registro a cada {@code refreshMs} (fase aleatória por cliente);
 *  - DNS: o cliente resolve o nome e guarda a resposta pelo TTL (alguns ignoram o TTL e guardam muito mais).
 *
 * Cada requisição vai para um endpoint sorteado da visão do cliente. Se o processo está fora do ar, ela falha
 * (conexão recusada ou timeout). Com health check passivo, o cliente tira da rotação, por 30 s, um endpoint
 * que acabou de falhar, como o outlier detection do exemplo 05.
 */
final class Fleet {

    enum Source { STATIC, REGISTRY, DNS }

    final class Client {
        List<Instance> view = new ArrayList<>();
        final Map<Instance, Double> ejectedUntil = new HashMap<>();
        double refreshMs;

        Instance pick() {
            List<Instance> ok = new ArrayList<>();
            for (Instance i : view) {
                Double until = ejectedUntil.get(i);
                if (until == null || until < sim.now) ok.add(i);
            }
            if (ok.isEmpty()) ok = view;               // todos ejetados: tenta mesmo assim (como o Envoy faz com panic threshold)
            if (ok.isEmpty()) return null;
            return ok.get(sim.rng.nextInt(ok.size()));
        }
    }

    final Sim sim;
    final Registry registry;
    final List<Instance> instances = new ArrayList<>();
    final List<Client> clients = new ArrayList<>();
    final Source source;
    boolean passiveHealthCheck;
    /** Quem o cliente consegue alcançar pela rede (numa partição, só a própria zona). */
    java.util.function.Predicate<Instance> reachable = i -> true;
    double serviceMinMs = 20, serviceMaxMs = 200;
    private int nextId = 1;

    long sent, ok, refused, lostInFlight, noEndpoints;
    /** Falhas e envios por janela de {@code bucketMs}, para a série no tempo. */
    final double bucketMs;
    final Map<Integer, long[]> buckets = new HashMap<>();

    Fleet(Sim sim, Registry registry, Source source, double bucketMs) {
        this.sim = sim;
        this.registry = registry;
        this.source = source;
        this.bucketMs = bucketMs;
    }

    Instance spawn(String zone) {
        int id = nextId++;
        Instance i = new Instance(id, "10.0." + (id / 250) + "." + (id % 250 + 1), zone);
        instances.add(i);
        return i;
    }

    /** Sobe uma instância nova e registra quando ela fica pronta (depois de {@code bootMs}). */
    Instance launch(String zone, double bootMs, double heartbeatMs) {
        Instance i = spawn(zone);
        if (registry != null) {
            sim.after(bootMs, () -> {
                if (!i.up) return;
                registry.register(i);
                registry.startHeartbeats(i, heartbeatMs);
            });
        }
        return i;
    }

    /** Instâncias que já estão no ar e registradas no instante zero. */
    List<Instance> bootstrap(int n, String zone, double heartbeatMs) {
        List<Instance> out = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            Instance i = spawn(zone);
            if (registry != null) {
                registry.register(i);
                registry.startHeartbeats(i, heartbeatMs);
            }
            out.add(i);
        }
        return out;
    }

    void crash(Instance i) {
        lostInFlight += i.kill();
    }

    /** Desligamento: opcionalmente avisa o registro antes, espera {@code drainMs} e mata o processo. */
    void stop(Instance i, boolean deregister, double drainMs) {
        if (deregister && registry != null) registry.deregister(i);
        if (drainMs <= 0) crash(i);
        else sim.after(drainMs, () -> crash(i));
    }

    /** Cria os clientes. Para STATIC, a visão é fixada agora; para as outras, atualizada a cada refreshMs. */
    void addClients(int n, double refreshMs, double stubbornFraction, double stubbornRefreshMs, double until) {
        List<Instance> initial = currentList();
        for (int c = 0; c < n; c++) {
            Client cl = new Client();
            cl.view = new ArrayList<>(initial);
            boolean stubborn = sim.rng.nextDouble() < stubbornFraction;
            cl.refreshMs = stubborn ? stubbornRefreshMs : refreshMs;
            clients.add(cl);
            if (source != Source.STATIC) {
                sim.every(sim.uniform(0, cl.refreshMs), cl.refreshMs, until, () -> cl.view = currentList());
            }
        }
    }

    private List<Instance> currentList() {
        if (registry != null) return registry.endpoints();
        List<Instance> out = new ArrayList<>();
        for (Instance i : instances) if (i.up) out.add(i);
        return out;
    }

    /** Tráfego de Poisson: {@code perSecond} requisições por segundo, de clientes sorteados, até {@code until}. */
    void traffic(double perSecond, double from, double until) {
        sim.at(from + sim.exp(1000 / perSecond), new Runnable() {
            public void run() {
                if (sim.now > until) return;
                send(clients.get(sim.rng.nextInt(clients.size())));
                sim.after(sim.exp(1000 / perSecond), this);
            }
        });
    }

    private void send(Client c) {
        sent++;
        long[] b = buckets.computeIfAbsent((int) (sim.now / bucketMs), k -> new long[2]);
        b[0]++;
        Instance i = c.pick();
        if (i == null) {
            noEndpoints++;
            b[1]++;
            return;
        }
        if (!i.up || !reachable.test(i)) {
            refused++;
            b[1]++;
            if (passiveHealthCheck) c.ejectedUntil.put(i, sim.now + 30_000);
            return;
        }
        i.inflight++;
        int gen = i.generation;
        sim.after(sim.uniform(serviceMinMs, serviceMaxMs), () -> {
            if (i.generation != gen) {               // o processo morreu no meio: já contado em lostInFlight
                buckets.computeIfAbsent((int) (sim.now / bucketMs), k -> new long[2])[1]++;
                return;
            }
            i.inflight--;
            i.served++;
            ok++;
        });
    }

    long failures() {
        return refused + lostInFlight + noEndpoints;
    }

    double failureRate() {
        return sent == 0 ? 0 : (double) failures() / sent;
    }

    /** Taxa de falha na janela [fromMs, toMs). */
    double failureRate(double fromMs, double toMs) {
        long s = 0, f = 0;
        for (int k = (int) (fromMs / bucketMs); k < (int) (toMs / bucketMs); k++) {
            long[] b = buckets.get(k);
            if (b != null) { s += b[0]; f += b[1]; }
        }
        return s == 0 ? 0 : (double) f / s;
    }
}
