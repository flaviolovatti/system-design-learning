package systemdesign.traffic.loadbalancer;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;

/**
 * Simulador de eventos discretos para comparar estratégias pela LATÊNCIA, não só pela
 * contagem de requisições.
 *
 * Modelo (fila M/M/k por servidor):
 *  - requisições chegam como um processo de Poisson (intervalos exponenciais);
 *  - cada servidor tem {@code workers} requisições em paralelo; o excesso espera numa fila FIFO;
 *  - o tempo de serviço é exponencial, com média própria de cada servidor (um pode ser lento);
 *  - latência = tempo na fila + tempo de serviço.
 *
 * O tempo é simulado (milissegundos em double), então 40 s de tráfego rodam em milissegundos
 * e o resultado é determinístico para a mesma semente.
 */
final class Simulation {

    record ServerSpec(String id, int workers, double meanServiceMs, int weight) {
        ServerSpec(String id, int workers, double meanServiceMs) {
            this(id, workers, meanServiceMs, 1);
        }
    }

    record Result(String name, double p50, double p99, double max, Map<String, Integer> perServer) {}

    private record Event(double time, boolean arrival, String server, double arrivedAt, LoadBalancer.Lease lease)
            implements Comparable<Event> {
        public int compareTo(Event o) {
            return Double.compare(time, o.time);
        }
    }

    private static final class Server {
        final ServerSpec spec;
        int busy;
        final Deque<Event> queue = new ArrayDeque<>();

        Server(ServerSpec spec) {
            this.spec = spec;
        }
    }

    /**
     * @param strategyFactory recebe a função de carga (ao vivo ou atrasada) e um RNG, e cria a estratégia
     * @param staleRefreshMs  0 = o LB vê a carga real; &gt; 0 = vê um snapshot atualizado a cada X ms
     */
    static Result run(List<ServerSpec> specs, double arrivalsPerMs, int requests, long seed, double staleRefreshMs,
                      BiFunction<ToIntFunction<Backend>, RandomGenerator, Strategy> strategyFactory) {
        Random rng = new Random(seed);
        Map<String, Server> servers = new LinkedHashMap<>();
        List<Backend> backends = specs.stream().map(s -> {
            servers.put(s.id(), new Server(s));
            return new Backend(s.id(), s.weight());
        }).toList();

        // Visão de carga: ao vivo, ou um snapshot que só é atualizado a cada staleRefreshMs.
        Map<Backend, Integer> snapshot = new HashMap<>();
        double[] clock = {0}, lastRefresh = {-1};
        ToIntFunction<Backend> view = staleRefreshMs <= 0 ? Backend::active : b -> {
            if (lastRefresh[0] < 0 || clock[0] - lastRefresh[0] >= staleRefreshMs) {
                backends.forEach(x -> snapshot.put(x, x.active()));
                lastRefresh[0] = clock[0];
            }
            return snapshot.get(b);
        };

        Strategy strategy = strategyFactory.apply(view, new Random(seed + 1));
        LoadBalancer lb = new LoadBalancer(backends, strategy, null);

        PriorityQueue<Event> events = new PriorityQueue<>();
        events.add(new Event(exp(rng, 1 / arrivalsPerMs), true, null, 0, null));
        double[] latencies = new double[requests];
        int arrived = 0, completed = 0;
        Map<String, Integer> perServer = new LinkedHashMap<>();
        specs.forEach(s -> perServer.put(s.id(), 0));

        while (completed < requests) {
            Event e = events.poll();
            clock[0] = e.time();
            if (e.arrival()) {
                LoadBalancer.Lease lease = lb.acquire();                    // o LB escolhe
                Server s = servers.get(lease.backend().id());
                perServer.merge(s.spec.id(), 1, Integer::sum);
                Event job = new Event(0, false, s.spec.id(), e.time(), lease);
                if (s.busy < s.spec.workers()) start(s, job, e.time(), rng, events);
                else s.queue.addLast(job);                                  // espera na fila do servidor
                if (++arrived < requests) {
                    events.add(new Event(e.time() + exp(rng, 1 / arrivalsPerMs), true, null, 0, null));
                }
            } else {
                Server s = servers.get(e.server());
                s.busy--;
                e.lease().release(true);
                latencies[completed++] = e.time() - e.arrivedAt();
                if (!s.queue.isEmpty()) start(s, s.queue.pollFirst(), e.time(), rng, events);
            }
        }

        Arrays.sort(latencies);
        return new Result(strategy.name(), pct(latencies, 0.50), pct(latencies, 0.99),
                latencies[latencies.length - 1], perServer);
    }

    private static void start(Server s, Event job, double now, Random rng, PriorityQueue<Event> events) {
        s.busy++;
        events.add(new Event(now + exp(rng, s.spec.meanServiceMs()), false, s.spec.id(), job.arrivedAt(), job.lease()));
    }

    private static double exp(Random rng, double mean) {
        return -mean * Math.log(1 - rng.nextDouble());
    }

    private static double pct(double[] sorted, double p) {
        return sorted[(int) Math.min(sorted.length - 1, Math.floor(p * sorted.length))];
    }
}
