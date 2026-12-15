package systemdesign.caching.lru;

import static systemdesign.common.Console.title;

import systemdesign.caching.lru.Policies.Policy;
import systemdesign.caching.lru.WritePolicies.Database;
import systemdesign.caching.lru.WritePolicies.Store;
import systemdesign.caching.lru.WritePolicies.WriteBehind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/**
 * Demo de cache LRU em 7 cenários.
 * Acompanhe a saída junto com docs/caching/09-lru-cache.html.
 */
public class LruCacheDemo {

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_stepByStep();
        scenario2_policiesVsWorkloads();
        scenario3_sizeVsHitRatio();
        scenario4_writePolicies();
        scenario5_staleRace();
        scenario6_stampede();
        scenario7_concurrency();
    }

    /** Capacidade 3: a ordem de uso e quem sai a cada passo. */
    static void scenario1_stepByStep() {
        title("Cenário 1 — LRU passo a passo (capacidade 3)");
        List<String> evicted = new ArrayList<>();
        LruCache<String, Integer> c = new LruCache<>(3, 0, System::currentTimeMillis, (k, v) -> evicted.add(k));
        String[][] ops = {{"put", "A"}, {"put", "B"}, {"put", "C"}, {"get", "A"}, {"put", "D"},
                {"get", "B"}, {"get", "C"}, {"put", "E"}, {"get", "A"}};
        System.out.printf("  %-8s | %-9s | %-24s | %s%n", "operação", "resultado", "mais recente → menos", "despejado");
        int v = 1;
        for (String[] op : ops) {
            evicted.clear();
            String result;
            if (op[0].equals("put")) {
                c.put(op[1], v++);
                result = "—";
            } else {
                result = c.get(op[1]) != null ? "HIT" : "MISS";
            }
            System.out.printf("  %-8s | %-9s | %-24s | %s%n", op[0] + "(" + op[1] + ")", result,
                    String.join(" → ", c.keysMostRecentFirst()), evicted.isEmpty() ? "" : evicted.get(0));
        }
        System.out.println("  » get(A) salvou A de ser despejado no put(D): o B, menos recente, saiu no lugar.");
    }

    /** Mesmo tamanho de cache, cargas diferentes: qual política acerta mais? */
    static void scenario2_policiesVsWorkloads() {
        title("Cenário 2 — Políticas × cargas (cache de 500 itens)");
        int cap = 500;
        Map<String, int[]> workloads = new java.util.LinkedHashMap<>();
        workloads.put("Zipf (10 mil chaves)", Policies.zipf(10_000, 1.0, 200_000, 1));
        workloads.put("Zipf + varreduras", Policies.zipfWithScans(10_000, 200_000, 1_000, 1_000, 2));
        workloads.put("Laço de 600 chaves", Policies.loop(600, 120_000));
        List<IntFunction<Policy>> policies = List.of(Policies::fifo, Policies::lru, Policies::lfu);

        System.out.printf("  %-22s | %7s | %7s | %7s | %s%n", "carga", "FIFO", "LRU", "LFU", "ÓTIMO (teto)");
        workloads.forEach((name, trace) -> {
            // Nas varreduras, contamos só os acessos normais (chaves < 10 mil): as leituras da varredura
            // são misses inevitáveis, e o que interessa é quanto ela prejudica as chaves quentes.
            java.util.function.IntPredicate counted = name.contains("varreduras") ? k -> k < 10_000 : k -> true;
            StringBuilder row = new StringBuilder();
            for (IntFunction<Policy> f : policies)
                row.append(String.format(" | %6.1f%%", 100 * Policies.hitRatio(f.apply(cap), trace, counted)));
            System.out.printf("  %-22s%s | %6.1f%%%n", name, row, 100 * Policies.optimalHitRatio(trace, cap, counted));
        });
        System.out.print("""
                » Zipf com popularidade estável: o LFU vence, porque contar acessos é o melhor preditor quando os
                  populares não mudam. O LRU fica no meio, e o FIFO por último.
                » Varreduras (a cada mil acessos, um job lê mil chaves frias que nunca voltam): a tabela conta só
                  os acessos normais. Cada varredura expulsa o conjunto quente do LRU e do FIFO; o LFU resiste,
                  porque chaves vistas uma vez só têm contagem baixa e saem primeiro.
                » Laço de 600 chaves num cache de 500: todo mundo acerta 0%, até o LFU, porque ele esquece a contagem
                  de quem foi despejado. O ótimo acerta 83%, mantendo 500 chaves fixas e recusando as outras.
                  Políticas de ADMISSÃO (TinyLFU, no Caffeine) fazem isso: só deixam entrar quem é mais frequente
                  que a vítima.
                """.indent(2));
    }

    /** Quanto cache comprar? Retornos decrescentes numa carga Zipf. */
    static void scenario3_sizeVsHitRatio() {
        title("Cenário 3 — Tamanho do cache × taxa de acerto (LRU, Zipf, 10 mil chaves)");
        int[] trace = Policies.zipf(10_000, 1.0, 300_000, 3);
        double hitMs = 0.5, missMs = 20;
        System.out.printf("  %-25s | %-9s | %s%n", "tamanho", "hit ratio", "latência média (hit 0,5 ms, miss 20 ms)");
        for (int size : new int[]{50, 100, 250, 500, 1000, 2000, 5000}) {
            double h = Policies.hitRatio(Policies.lru(size), trace);
            System.out.printf("  %,6d (%4.1f%% das chaves) | %8.1f%% | %5.1f ms%n", size, 100.0 * size / 10_000, 100 * h,
                    h * hitMs + (1 - h) * missMs);
        }
        System.out.println("  » Cada vez que o cache dobra, o acerto sobe ~8 a 11 pontos: o ganho POR ITEM cai pela metade a cada dobra.");
        System.out.println("    Com 5% das chaves, a latência média já cai de 20 ms para 8,6 ms.");
    }

    /** Cache-aside × write-through × write-behind sob a mesma carga. */
    static void scenario4_writePolicies() {
        title("Cenário 4 — Políticas de escrita: 10 mil operações em 200 chaves, 30% escritas");
        System.out.printf("  %-14s | %-14s | %-14s | %-20s | %s%n", "política", "escritas banco", "leituras banco",
                "custo médio escrita", "banco atualizado?");
        for (String kind : List.of("cache-aside", "write-through", "write-behind")) {
            Database db = new Database();
            for (int k = 0; k < 200; k++) db.data.put("k" + k, "v0");
            Store store = switch (kind) {
                case "cache-aside" -> WritePolicies.cacheAside(db, 100);
                case "write-through" -> WritePolicies.writeThrough(db, 100);
                default -> new WriteBehind(db, 100);
            };
            int[] keys = Policies.zipf(200, 1.0, 10_000, 4);
            Random rng = new Random(5);
            double writeCost = 0;
            int writes = 0, staleDb = 0;
            for (int i = 0; i < keys.length; i++) {
                String k = "k" + keys[i];
                if (rng.nextDouble() < 0.3) {
                    writeCost += store.write(k, "v" + (i + 1));
                    writes++;
                    if (!("v" + (i + 1)).equals(db.data.get(k))) staleDb++;    // banco ainda não tem o valor novo
                } else {
                    store.read(k);
                }
                if (store instanceof WriteBehind wb && (i + 1) % 500 == 0) wb.flush();   // flush a cada 500 ops
            }
            System.out.printf("  %-14s | %,14d | %,14d | %14.1f ms    | %s%n", kind, db.writes, db.reads, writeCost / writes,
                    staleDb == 0 ? "na hora" : "só no flush (a cada 500 operações)");
            if (store instanceof WriteBehind wb) {
                for (int i = 0; i < 300; i++) store.write("k" + keys[i], "x" + i);   // escritas depois do último flush
                System.out.printf("  %-14s   → %,d escritas aceitas viraram %,d no banco; se o processo cair agora, perde %d chaves%n",
                        "", wb.writesAccepted, db.writes, wb.crash());
            }
        }
        System.out.print("""
                » Cache-aside e write-through escrevem no banco a cada escrita; o write-behind junta várias escritas
                  na mesma chave numa só e responde em 0,5 ms, mas o banco fica para trás e uma queda perde dados.
                » Write-through lê menos do banco: a escrita já deixa o valor novo no cache, sem precisar recarregar.
                """.indent(2));
    }

    /** A corrida clássica do cache-aside que deixa um valor velho no cache. */
    static void scenario5_staleRace() {
        title("Cenário 5 — Corrida no cache-aside: leitura lenta + escrita = valor velho no cache");
        long[] now = {0};
        Map<String, Integer> db = new HashMap<>(Map.of("preço", 100));
        LruCache<String, Integer> cache = new LruCache<>(10, 60_000, () -> now[0], (k, v) -> {});

        System.out.println("  t=0     leitor: cache.get(preço) → MISS");
        cache.get("preço");
        int readerSaw = db.get("preço");
        System.out.println("  t=1     leitor: lê o banco → 100 … e fica lento (GC, rede) antes de gravar no cache");
        now[0] = 2;
        db.put("preço", 120);
        cache.remove("preço");
        System.out.println("  t=2     escritor: banco ← 120; cache.remove(preço)   (invalidação correta)");
        now[0] = 3;
        cache.put("preço", readerSaw);
        System.out.println("  t=3     leitor: acorda e faz cache.put(preço, 100)   ← o valor VELHO volta para o cache");
        now[0] = 30_000;
        System.out.printf("  t=30 s  cache.get(preço) → %d, banco → %d   (errado por até 60 s, o TTL)%n", cache.get("preço"), db.get("preço"));
        now[0] = 60_003;
        System.out.printf("  t=60 s  cache.get(preço) → %s (expirou)   → recarrega 120%n", cache.get("preço"));
        System.out.print("""
                » Apagar em vez de atualizar o cache evita a maioria das corridas, mas não esta.
                » Defesas: TTL sempre (limita quanto tempo o erro dura); versão no valor (só grava se for mais novo);
                  ou apagar de novo alguns instantes depois da escrita ("delayed double delete").
                """.indent(2));
    }

    /** Uma chave quente expira e 100 requisições chegam juntas. */
    /** Premissas do modelo de tempo do cenário 6 (não é medição): pool de conexões do banco e custo da consulta. */
    static final int DB_CONNECTIONS = 10, DB_QUERY_MS = 100;

    static void scenario6_stampede() throws InterruptedException {
        title("Cenário 6 — Cache stampede: a chave da home expira com 100 requisições simultâneas");
        for (boolean coalesce : new boolean[]{false, true}) {
            AtomicInteger dbCalls = new AtomicInteger();
            LruCache<String, String> cache = new LruCache<>(10);
            SingleFlight<String, String> flight = new SingleFlight<>();
            CountDownLatch go = new CountDownLatch(1);
            // todas as 100 leem o cache antes de qualquer uma ir ao banco: o pior caso, sempre igual
            java.util.concurrent.CyclicBarrier allMissed = new java.util.concurrent.CyclicBarrier(100);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 100; i++) {
                    pool.submit(() -> {
                        go.await();
                        String v = cache.get("home");
                        allMissed.await();
                        if (v == null) {
                            java.util.concurrent.Callable<String> loadFromDb = () -> {
                                dbCalls.incrementAndGet();
                                Thread.sleep(100);                       // consulta pesada
                                return "<html>home</html>";
                            };
                            v = coalesce ? flight.load("home", loadFromDb) : loadFromDb.call();
                            cache.put("home", v);
                        }
                        return v;
                    });
                }
                go.countDown();
            }
            int calls = dbCalls.get();
            long modeledMs = (long) Math.ceil(calls / (double) DB_CONNECTIONS) * DB_QUERY_MS;
            System.out.printf("  %-28s consultas ao banco: %3d | última resposta em ~%,d ms (modelo: %d conexões, %d ms por consulta)%n",
                    coalesce ? "COM single-flight:" : "SEM proteção:", calls, modeledMs, DB_CONNECTIONS, DB_QUERY_MS);
        }
        System.out.print("""
                » Sem proteção, todas as 100 dão miss juntas e fazem a mesma consulta: o banco recebe 100× a carga
                  exatamente na chave mais acessada.
                » Com single-flight, uma busca e as outras 99 esperam o resultado dela.
                » Outras defesas: renovar antes de expirar (refresh-ahead), servir o valor velho enquanto recarrega
                  (stale-while-revalidate) e TTL com jitter, para várias chaves não expirarem juntas.
                """.indent(2));
    }

    /** 8 threads martelando o mesmo LruCache: a estrutura continua consistente? */
    static void scenario7_concurrency() throws InterruptedException {
        title("Cenário 7 — Concorrência: 8 threads × 200 mil operações num LRU de 1.000 itens");
        // 1) números de hit ratio e despejos: as 8 sequências intercaladas uma operação por vez, sempre na mesma ordem
        int[][] streams = new int[8][];
        for (int t = 0; t < 8; t++) streams[t] = Policies.zipf(5_000, 1.0, 200_000, 100 + t);
        LruCache<Integer, Integer> det = new LruCache<>(1000);
        for (int i = 0; i < 200_000; i++)
            for (int t = 0; t < 8; t++) { int k = streams[t][i]; if (det.get(k) == null) det.put(k, k); }
        System.out.printf("  intercalado (determinístico): 1,6 milhão de operações | hit ratio %.1f%% | despejos %,d%n",
                100 * det.hitRatio(), det.evictions());
        // 2) as mesmas sequências em 8 threads de verdade: a ordem muda a cada execução, a estrutura não pode quebrar
        LruCache<Integer, Integer> c = new LruCache<>(1000);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int t = 0; t < 8; t++) {
                int seed = t;
                pool.submit(() -> {
                    go.await();
                    for (int k : streams[seed]) if (c.get(k) == null) c.put(k, k);
                    return null;
                });
            }
            go.countDown();
        }
        System.out.printf("  8 threads de verdade: 1,6 milhão de operações | estrutura consistente (lista e mapa de acordo): %s%n",
                c.checkInvariants() ? "sim" : "NÃO");
        System.out.println("  » Um lock exclusivo mantém lista e mapa sempre de acordo. Com muitas threads ele vira gargalo:");
        System.out.println("    é aí que entram caches com buffers de acesso (Caffeine) ou particionados em segmentos.");
    }
}
