package systemdesign.partitioning.consistenthashing;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Demo de consistent hashing em 6 cenários.
 * Acompanhe a saída junto com docs/partitioning/04-consistent-hashing.html.
 */
public class ConsistentHashingDemo {

    private static final HashFunction MD5 = HashFunction.md5();
    private static final int KEYS = 100_000;

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_cacheHitRateAfterScaling();
        scenario2_vnodesBalance();
        scenario3_nodeFailure();
        scenario4_replication();
        scenario5_weights();
        scenario6_concurrentLookups();
    }

    /** Cluster de cache com 4 nós e 100 mil chaves. Entra um 5º nó: quanto do cache sobrevive? */
    static void scenario1_cacheHitRateAfterScaling() {
        title("Cenário 1 — Cache com 4 nós recebe um 5º nó (100 mil chaves)");
        for (NodeLocator locator : List.of(new ModuloLocator(MD5), new ConsistentHashRing(MD5, 100))) {
            CacheCluster cluster = new CacheCluster(locator);
            for (String n : List.of("A", "B", "C", "D")) cluster.addNode(n);
            for (int i = 0; i < KEYS; i++) cluster.put("user:" + i, "v" + i);   // cache aquecido

            cluster.addNode("E");
            cluster.resetStats();
            for (int i = 0; i < KEYS; i++) cluster.get("user:" + i);          // todo mundo lê de novo

            System.out.printf("  %-20s hit rate depois de adicionar E: %5.1f%%  → %5.1f%% das chaves mudaram de nó%n",
                    cluster.locatorName(), cluster.hitRate() * 100, (1 - cluster.hitRate()) * 100);
        }
        System.out.print("""
                » hash % N: 80% de miss de uma vez. Num cache na frente de um banco, isso é uma avalanche
                  de consultas exatamente quando você estava tentando ganhar capacidade.
                » anel: só ~20% (1/5) muda, que é o mínimo possível: o nó novo precisa ficar com a parte dele.
                """.indent(2));
    }

    /** Equilíbrio de carga conforme o número de vnodes por nó. */
    static void scenario2_vnodesBalance() {
        title("Cenário 2 — Equilíbrio entre 4 nós conforme os vnodes (ideal: 25% cada)");
        System.out.printf("  %-9s | %-7s %-7s %-7s %-7s | %s%n", "vnodes", "A", "B", "C", "D", "mais carregado ÷ média");
        for (int vnodes : new int[]{1, 10, 100, 1000}) {
            ConsistentHashRing ring = new ConsistentHashRing(MD5, vnodes);
            for (String n : List.of("A", "B", "C", "D")) ring.addNode(n);
            Map<String, Integer> counts = countKeys(ring, List.of("A", "B", "C", "D"));
            double max = counts.values().stream().mapToInt(Integer::intValue).max().orElse(0);
            StringBuilder row = new StringBuilder();
            counts.values().forEach(c -> row.append(String.format("%-7s ", pct(c))));
            System.out.printf("  %-9d | %s| %.2f×%n", vnodes, row, max / (KEYS / 4.0));
        }
        System.out.print("""
                » Com 1 ponto por nó, os arcos do anel saem do tamanho que o hash quiser: um nó fica sobrecarregado.
                » Mais vnodes = arcos menores e misturados = carga perto do ideal. Acima de ~100 o ganho é marginal; o custo é memória e log(n) no lookup.
                """.indent(2));
    }

    /** O nó C cai. Para onde vão as chaves dele? */
    static void scenario3_nodeFailure() {
        title("Cenário 3 — O nó C cai: quem herda as chaves dele?");
        for (int vnodes : new int[]{1, 100}) {
            ConsistentHashRing ring = new ConsistentHashRing(MD5, vnodes);
            for (String n : List.of("A", "B", "C", "D")) ring.addNode(n);

            Map<String, String> before = new HashMap<>();
            for (int i = 0; i < KEYS; i++) before.put("user:" + i, ring.nodeFor("user:" + i));
            ring.removeNode("C");

            Map<String, Integer> inherited = new LinkedHashMap<>();
            List.of("A", "B", "D").forEach(n -> inherited.put(n, 0));
            int movedFromOthers = 0;
            for (Map.Entry<String, String> e : before.entrySet()) {
                String now = ring.nodeFor(e.getKey());
                if (e.getValue().equals("C")) inherited.merge(now, 1, Integer::sum);
                else if (!now.equals(e.getValue())) movedFromOthers++;
            }
            System.out.printf("  %4d vnodes: chaves de C foram para %s | chaves de outros nós que mudaram: %d%n",
                    vnodes, inherited, movedFromOthers);
        }
        System.out.print("""
                » Em ambos os casos, SÓ as chaves de C se movem (0 movimentos entre A, B e D).
                » Com 1 vnode, toda a carga de C cai num único vizinho, que pode cair também (falha em cascata).
                  Com 100 vnodes, ela se espalha pelos sobreviventes.
                """.indent(2));
    }

    /** Lista de preferência para 3 réplicas, antes e depois de B cair. */
    static void scenario4_replication() {
        title("Cenário 4 — Replicação: 3 réplicas por chave (lista de preferência)");
        ConsistentHashRing ring = new ConsistentHashRing(MD5, 100);
        for (String n : List.of("A", "B", "C", "D", "E")) ring.addNode(n);
        List<String> keys = List.of("user:42", "cart:7", "order:1001", "session:abc");

        Map<String, List<String>> before = new LinkedHashMap<>();
        keys.forEach(k -> before.put(k, ring.nodesFor(k, 3)));
        ring.removeNode("B");

        System.out.printf("  %-12s | %-15s | %s%n", "chave", "com B", "B caiu");
        for (String k : keys) {
            System.out.printf("  %-12s | %-15s | %s%n", k, before.get(k), ring.nodesFor(k, 3));
        }
        System.out.print("""
                » As réplicas são os 3 primeiros nós FÍSICOS distintos no sentido horário.
                » Quando B cai, quem não tinha B não muda nada. Quem tinha B perde só B, e o próximo da fila
                  entra no lugar (no Dynamo, esse nó recebe "hinted handoff" até B voltar).
                """.indent(2));
    }

    /** Nó com o dobro de capacidade recebe o dobro de vnodes. */
    static void scenario5_weights() {
        title("Cenário 5 — Pesos: C é uma máquina 2× maior");
        ConsistentHashRing ring = new ConsistentHashRing(MD5, 100);
        ring.addNode("A", 1);
        ring.addNode("B", 1);
        ring.addNode("C", 2);
        Map<String, Integer> counts = countKeys(ring, List.of("A", "B", "C"));
        counts.forEach((n, c) -> System.out.printf("  %s: %s das chaves%n", n, pct(c)));
        System.out.printf("  fração do anel (ownership): %s%n", formatShares(ring.ownership()));
        System.out.println("  » Esperado: 25% / 25% / 50%. O peso é só \"mais pontos no anel\".");
    }

    /** Leitores fazem lookups sem lock enquanto um escritor muda a topologia. */
    static void scenario6_concurrentLookups() throws InterruptedException {
        title("Cenário 6 — 4 threads fazendo lookups enquanto nós entram e saem");
        ConsistentHashRing ring = new ConsistentHashRing(MD5, 100);
        for (String n : List.of("A", "B", "C", "D")) ring.addNode(n);

        // Números fixos dos dois lados (a sobreposição exata entre eles varia, mas não é impressa):
        // 4 leitores × 200 mil lookups e 1 escritor com 1.000 pares entra/sai de um nó E.
        AtomicLong lookups = new AtomicLong(), errors = new AtomicLong();
        CountDownLatch writerStarted = new CountDownLatch(1);
        int[] changes = {0};
        try (ExecutorService pool = Executors.newFixedThreadPool(5)) {
            pool.submit(() -> {
                writerStarted.countDown();
                for (int i = 0; i < 1_000; i++) {
                    ring.addNode("E");
                    ring.removeNode("E");
                    changes[0] += 2;
                }
            });
            for (int t = 0; t < 4; t++) {
                int seed = t;
                pool.submit(() -> {
                    try {
                        writerStarted.await();
                        for (int i = 0; i < 200_000; i++) {
                            String owner = ring.nodeFor("k:" + seed + ":" + i);
                            if (owner == null) errors.incrementAndGet();   // anel "pela metade" daria null
                            lookups.incrementAndGet();
                        }
                    } catch (RuntimeException | InterruptedException e) {
                        errors.incrementAndGet();
                    }
                });
            }
        }
        System.out.printf("  Mudanças de topologia durante o teste: %,d (1.000 vezes: E entra e sai)%n", changes[0]);
        System.out.printf("  Lookups: %,d | erros: %d%n", lookups.get(), errors.get());
        System.out.println("  » Copy-on-write: cada lookup lê um anel completo e imutável. Sem lock no caminho de leitura.");
    }

    // ---------- helpers ----------

    private static Map<String, Integer> countKeys(NodeLocator locator, List<String> nodes) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        nodes.forEach(n -> counts.put(n, 0));
        for (int i = 0; i < KEYS; i++) counts.merge(locator.nodeFor("user:" + i), 1, Integer::sum);
        return counts;
    }

    private static String pct(int count) {
        return String.format("%.1f%%", 100.0 * count / KEYS);
    }

    private static String formatShares(Map<String, Double> shares) {
        List<String> parts = new ArrayList<>();
        new java.util.TreeMap<>(shares).forEach((n, s) -> parts.add(String.format("%s=%.1f%%", n, s * 100)));
        return String.join(", ", parts);
    }
}
