package systemdesign.ratelimiting.tokenbucket;

import static systemdesign.common.Console.title;

import systemdesign.ratelimiting.common.ApiGateway;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.FakeClock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Demo do rate limiter Token Bucket em 4 cenários.
 * Rode este main e acompanhe a saída junto com o diagrama em docs/ratelimiting/01-rate-limiter-token-bucket.html.
 */
public class TokenBucketDemo {

    public static void main(String[] args) throws Exception {
        scenario1_burstAndRefill();
        scenario2_perClientIsolation();
        scenario3_weightedRequests();
        scenario4_concurrency();
    }

    /** Capacidade 5, refill 1 token/s: rajada inicial, bloqueio e recuperação ao longo do tempo. */
    static void scenario1_burstAndRefill() {
        title("Cenário 1 — Rajada e reposição (capacidade=5, taxa=1 token/s)");
        FakeClock clock = new FakeClock();
        ApiGateway gateway = new ApiGateway(
                new TokenBucketRateLimiter(5, 1.0, clock),
                req -> "OK " + req.path());

        log(clock, "Cliente dispara 7 requisições de uma vez (balde começa cheio):");
        for (int i = 1; i <= 7; i++) {
            send(clock, gateway, "alice", i);
        }

        clock.advance(Duration.ofMillis(2500));
        log(clock, "Passaram 2,5s -> pingaram 2,5 tokens. Envia mais 3:");
        for (int i = 8; i <= 10; i++) {
            send(clock, gateway, "alice", i);
        }

        clock.advance(Duration.ofSeconds(60));
        log(clock, "Ocioso por 60s -> balde enche, mas NUNCA passa da capacidade (5):");
        for (int i = 11; i <= 16; i++) {
            send(clock, gateway, "alice", i);
        }
    }

    /** Cada cliente tem seu próprio balde: o abuso de um não afeta o outro. */
    static void scenario2_perClientIsolation() {
        title("Cenário 2 — Isolamento por cliente (capacidade=3, taxa=1 token/s)");
        FakeClock clock = new FakeClock();
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(3, 1.0, clock);
        ApiGateway gateway = new ApiGateway(limiter, req -> "OK");

        log(clock, "alice esgota a cota dela:");
        for (int i = 1; i <= 5; i++) send(clock, gateway, "alice", i);
        log(clock, "bob continua com o balde cheio:");
        for (int i = 1; i <= 2; i++) send(clock, gateway, "bob", i);
        log(clock, "Baldes em memória: " + limiter.trackedClients());
    }

    /** Requisições podem custar mais de 1 token (ex.: endpoint de export pesado). */
    static void scenario3_weightedRequests() {
        title("Cenário 3 — Requisições com peso (capacidade=10, taxa=2 tokens/s)");
        FakeClock clock = new FakeClock();
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 2.0, clock);

        consume(clock, limiter, "GET /items        (custo 1)", 1);
        consume(clock, limiter, "POST /export      (custo 8)", 8);
        consume(clock, limiter, "POST /export      (custo 8)", 8);
        clock.advance(Duration.ofSeconds(3));
        log(clock, "Passaram 3s -> +6 tokens");
        consume(clock, limiter, "POST /export      (custo 8)", 8);
    }

    /**
     * 8 threads x 25 requisições = 200 tentativas simultâneas no MESMO balde, com o tempo
     * congelado. Se a implementação for thread-safe, exatamente 50 (a capacidade) passam.
     * Sem o synchronized, duas threads poderiam ler "tokens = 1" ao mesmo tempo e ambas consumir.
     */
    static void scenario4_concurrency() throws InterruptedException {
        title("Cenário 4 — Concorrência (capacidade=50, 8 threads x 25 requisições)");
        FakeClock clock = new FakeClock();   // tempo parado: nenhum token novo durante o teste
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(50, 10.0, clock);

        int threads = 8, requestsPerThread = 25;
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Runnable> tasks = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            tasks.add(() -> {
                try {
                    start.await();          // todas largam juntas para maximizar a disputa
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < requestsPerThread; i++) {
                    if (limiter.tryAcquire("hot-client").allowed()) allowed.incrementAndGet();
                    else denied.incrementAndGet();
                }
            });
        }

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            tasks.forEach(pool::submit);
            start.countDown();
        } // close() aguarda todas as tarefas terminarem

        System.out.printf("  Tentativas: %d | Liberadas: %d | Negadas: %d -> %s%n",
                threads * requestsPerThread, allowed.get(), denied.get(),
                allowed.get() == 50 ? "OK, nenhum token gasto duas vezes" : "ERRO de concorrência!");
    }

    // ---------- helpers de saída ----------

    private static void send(FakeClock clock, ApiGateway gateway, String client, int n) {
        ApiGateway.Response resp = gateway.handle(new ApiGateway.Request(client, "/orders"));
        System.out.printf("  t=%5.1fs  %-5s req #%-2d -> %s%n", clock.elapsedSeconds(), client, n, resp);
    }

    private static void consume(FakeClock clock, TokenBucketRateLimiter limiter, String label, int cost) {
        Decision d = limiter.tryAcquire("carol", cost);
        System.out.printf("  t=%5.1fs  %s -> %s (restam %d%s)%n",
                clock.elapsedSeconds(), label, d.allowed() ? "LIBERADA" : "NEGADA  ",
                d.remaining(),
                d.allowed() ? "" : ", tente em " + d.retryAfter().toMillis() + "ms");
    }

    private static void log(FakeClock clock, String msg) {
        System.out.printf("  t=%5.1fs  » %s%n", clock.elapsedSeconds(), msg);
    }
}
