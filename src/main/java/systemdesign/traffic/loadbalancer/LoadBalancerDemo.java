package systemdesign.traffic.loadbalancer;

import static systemdesign.common.Console.title;

import systemdesign.traffic.loadbalancer.Simulation.Result;
import systemdesign.traffic.loadbalancer.Simulation.ServerSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;

/**
 * Demo do load balancer em 5 cenários.
 * Acompanhe a saída junto com docs/traffic/05-load-balancer.html.
 */
public class LoadBalancerDemo {

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_sequences();
        scenario2_slowBackend();
        scenario3_staleInformation();
        scenario4_outlierDetection();
        scenario5_concurrency();
    }

    /** Ordem de escolha de round robin e weighted round robin suave. */
    static void scenario1_sequences() {
        title("Cenário 1 — Ordem das escolhas");
        List<Backend> abc = List.of(new Backend("A"), new Backend("B"), new Backend("C"));
        System.out.println("  Round robin (A, B, C):            " + picks(new RoundRobin(), abc, 9));

        List<Backend> weighted = List.of(new Backend("A", 5), new Backend("B", 1), new Backend("C", 1));
        System.out.println("  Weighted RR suave (A=5, B=1, C=1): " + picks(new SmoothWeightedRoundRobin(), weighted, 14));
        System.out.println("  Weighted RR ingênuo faria:         A A A A A B C A A A A A B C");
        System.out.println("  » Mesma proporção 5:1:1, mas o suave espalha B e C pelo ciclo (A A B A C A A) em vez de um bloco de 5 A.");
    }

    /** 4 servidores iguais no papel; D está 3× mais lento. Quem percebe? */
    static void scenario2_slowBackend() {
        title("Cenário 2 — Um backend lento (D: 60 ms vs 20 ms), carga de 75%, 40 mil requisições");
        List<ServerSpec> specs = List.of(
                new ServerSpec("A", 4, 20), new ServerSpec("B", 4, 20),
                new ServerSpec("C", 4, 20), new ServerSpec("D", 4, 60));
        List<ServerSpec> weightedSpecs = List.of(
                new ServerSpec("A", 4, 20, 3), new ServerSpec("B", 4, 20, 3),
                new ServerSpec("C", 4, 20, 3), new ServerSpec("D", 4, 60, 1));
        // capacidade: 3 × (4/20) + 4/60 = 0,667 req/ms → 75% = 0,5 req/ms
        double lambda = 0.5;
        int n = 40_000;

        header();
        print(Simulation.run(specs, lambda, n, 7, 0, (load, rng) -> new RoundRobin()));
        print(Simulation.run(specs, lambda, n, 7, 0, (load, rng) -> new RandomChoice(rng)));
        print(Simulation.run(weightedSpecs, lambda, n, 7, 0, (load, rng) -> new SmoothWeightedRoundRobin()), " (pesos 3:3:3:1)");
        print(Simulation.run(specs, lambda, n, 7, 0, LeastConnections::new));
        print(Simulation.run(specs, lambda, n, 7, 0, PowerOfTwoChoices::new));
        System.out.print("""
                » D aguenta 4/60 = 0,067 req/ms. Round robin e random mandam 1/4 de 0,5 = 0,125 req/ms:
                  quase o dobro. A fila de D cresce sem parar e o p99 vira dezenas de segundos.
                » Weighted RR resolve SE alguém configurou os pesos certos. Mas lentidão costuma ser
                  inesperada (GC, disco, vizinho barulhento) e pesos estáticos não se adaptam.
                » Least connections e P2C percebem sozinhos: D devolve as requisições devagar, o contador
                  dele fica alto e ele recebe menos. Nenhuma configuração necessária.
                """.indent(2));
    }

    /** Vários LBs com informação de carga atrasada (snapshot a cada 200 ms). */
    static void scenario3_staleInformation() {
        title("Cenário 3 — Informação de carga atrasada: 8 servidores iguais, carga de 75%");
        List<ServerSpec> specs = new ArrayList<>();
        for (char c = 'A'; c <= 'H'; c++) specs.add(new ServerSpec(String.valueOf(c), 4, 20));
        double lambda = 1.2;   // capacidade 8 × 4/20 = 1,6 req/ms
        int n = 60_000;

        List<BiFunction<ToIntFunction<Backend>, RandomGenerator, Strategy>> strategies = List.of(
                (load, rng) -> new RandomChoice(rng), LeastConnections::new, PowerOfTwoChoices::new);
        System.out.printf("  %-20s | %-24s | %s%n", "", "carga ao vivo", "snapshot a cada 200 ms");
        System.out.printf("  %-20s | %-11s %-12s | %-11s %s%n", "estratégia", "p50", "p99", "p50", "p99");
        for (var factory : strategies) {
            Result live = Simulation.run(specs, lambda, n, 11, 0, factory);
            Result stale = Simulation.run(specs, lambda, n, 11, 200, factory);
            System.out.printf("  %-20s | %-11s %-12s | %-11s %s%n", live.name(),
                    ms(live.p50()), ms(live.p99()), ms(stale.p50()), ms(stale.p99()));
        }
        System.out.print("""
                » Com carga ao vivo, least connections é o melhor. Com o snapshot atrasado, ele vira o PIOR:
                  durante 200 ms todas as ~240 requisições vão para o mesmo "menos carregado" (efeito manada).
                » P2C piora bem menos (p99 de 93 para 178 ms): o "menos carregado" só ganha quando é sorteado num par.
                » É por isso que LBs distribuídos (Envoy, Linkerd, Finagle) usam P2C, e não least connections global.
                """.indent(2));
    }

    /** D começa a responder 503 em t=2 s e se recupera em t=7 s. */
    static void scenario4_outlierDetection() {
        title("Cenário 4 — Health check passivo: D responde 503 entre t=2s e t=7s");
        for (boolean withDetector : new boolean[]{false, true}) {
            long[] now = {0};
            List<String> log = new ArrayList<>();
            List<Backend> pool = List.of(new Backend("A"), new Backend("B"), new Backend("C"), new Backend("D"));
            OutlierDetector detector = withDetector
                    ? new OutlierDetector(() -> now[0], 3, 1000, 0.5, log::add)
                    : null;
            LoadBalancer lb = new LoadBalancer(pool, new RoundRobin(), detector);

            int errors = 0;
            for (int i = 0; i < 1000; i++) {                 // 1 requisição a cada 10 ms durante 10 s
                now[0] = i * 10L;
                LoadBalancer.Lease lease = lb.acquire();
                boolean dIsBroken = now[0] >= 2000 && now[0] < 7000;
                boolean ok = !(lease.backend().id().equals("D") && dIsBroken);
                if (!ok) errors++;
                lease.release(ok);
            }
            System.out.printf("  %s: %d erros 503 de 1.000 requisições%n",
                    withDetector ? "COM outlier detection (3 falhas → ejeta 1 s, dobrando)" : "SEM health check", errors);
            log.forEach(e -> System.out.println("      " + e));
        }
        System.out.print("""
                » Sem health check, 1 em cada 4 requisições cai em D durante a falha: 125 erros.
                » Com outlier detection, cada "tentativa" de D custa 3 erros, e as ejeções ficam cada vez
                  mais longas (1 s, 2 s, 4 s). Quando D se recupera, ele volta na próxima readmissão.
                » Retry em outro backend (não mostrado) esconderia até esses poucos erros do cliente.
                """.indent(2));
    }

    /** Round robin com 8 threads: distribuição exata; leases sempre voltam a zero. */
    static void scenario5_concurrency() throws InterruptedException {
        title("Cenário 5 — Concorrência: 8 clientes × 10 mil requisições");
        // (a) números: 8 clientes intercalados de forma determinística. Em cada rodada, os 8 pegam um
        //     backend (todos seguram a vaga ao mesmo tempo) e depois os 8 devolvem. Sempre a mesma saída.
        System.out.println("  (a) intercalado determinístico: em cada rodada os 8 clientes pegam um backend e só depois devolvem");
        for (boolean useP2c : new boolean[]{false, true}) {
            List<Backend> pool = List.of(new Backend("A"), new Backend("B"), new Backend("C"), new Backend("D"));
            LoadBalancer lb = new LoadBalancer(pool,
                    useP2c ? new PowerOfTwoChoices(Backend::active, new Random(3)) : new RoundRobin(), null);
            Map<String, Integer> counts = new java.util.TreeMap<>();
            int maxActive = 0;
            LoadBalancer.Lease[] held = new LoadBalancer.Lease[8];
            for (int round = 0; round < 10_000; round++) {
                for (int c = 0; c < 8; c++) {
                    held[c] = lb.acquire();
                    counts.merge(held[c].backend().id(), 1, Integer::sum);
                    maxActive = Math.max(maxActive, held[c].backend().active());
                }
                for (int c = 0; c < 8; c++) held[c].release(true);
            }
            int leftover = pool.stream().mapToInt(Backend::active).sum();
            System.out.printf("      %-20s %s | active no fim: %d (pico num backend: %d)%n", lb.strategyName(), counts, leftover, maxActive);
        }
        // (b) as mesmas regras com 8 threads de verdade: a distribuição do P2C muda a cada execução,
        //     mas os totais e o "todo acquire tem seu release" não podem mudar.
        List<Backend> pool = List.of(new Backend("A"), new Backend("B"), new Backend("C"), new Backend("D"));
        LoadBalancer rr = new LoadBalancer(pool, new RoundRobin(), null);
        LoadBalancer p2c = new LoadBalancer(pool, new PowerOfTwoChoices(Backend::active, new Random(3)), null);
        System.out.println("  (b) 8 threads de verdade, conferindo só o que não pode variar:");
        for (LoadBalancer lb : List.of(rr, p2c)) {
            Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
            CountDownLatch start = new CountDownLatch(1);
            try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
                for (int t = 0; t < 8; t++) {
                    threads.submit(() -> {
                        start.await();
                        for (int i = 0; i < 10_000; i++) {
                            LoadBalancer.Lease lease = lb.acquire();
                            counts.computeIfAbsent(lease.backend().id(), k -> new AtomicInteger()).incrementAndGet();
                            lease.release(true);
                        }
                        return null;
                    });
                }
                start.countDown();
            }
            int total = counts.values().stream().mapToInt(AtomicInteger::get).sum();
            int leftover = pool.stream().mapToInt(Backend::active).sum();
            boolean rrExact = counts.values().stream().allMatch(c -> c.get() == 20_000);
            System.out.printf("      %-20s total %,d | active no fim: %d%s%n", lb.strategyName(), total, leftover,
                    lb == rr ? (rrExact ? " | 20.000 exatos para cada: sim" : " | 20.000 exatos para cada: NÃO") : "");
        }
        System.out.println("  » Round robin: exatamente 20.000 para cada (AtomicLong). Todo acquire teve seu release.");
        System.out.println("  » Com backends iguais, round robin é o equilíbrio perfeito (pico 2 = 8 vagas / 4). P2C fica a");
        System.out.println("    menos de 0,3% de 20.000 em cada um, mas o sorteio às vezes empilha mais vagas num só (pico 4):");
        System.out.println("    sua vantagem aparece quando os backends são diferentes (cenários 2 e 3), não aqui.");
    }

    // ---------- helpers ----------

    private static String picks(Strategy s, List<Backend> pool, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s.choose(pool).id()).append(' ');
        return sb.toString().trim();
    }

    private static void header() {
        System.out.printf("  %-36s | %-9s %-10s %-10s | %s%n", "estratégia", "p50", "p99", "máx", "% em D");
    }

    private static void print(Result r) {
        print(r, "");
    }

    private static void print(Result r, String suffix) {
        int total = r.perServer().values().stream().mapToInt(Integer::intValue).sum();
        System.out.printf("  %-36s | %-9s %-10s %-10s | %.1f%%%n", r.name() + suffix,
                ms(r.p50()), ms(r.p99()), ms(r.max()), 100.0 * r.perServer().get("D") / total);
    }

    private static String ms(double v) {
        return v >= 10_000 ? String.format("%.1f s", v / 1000) : String.format("%.0f ms", v);
    }
}
