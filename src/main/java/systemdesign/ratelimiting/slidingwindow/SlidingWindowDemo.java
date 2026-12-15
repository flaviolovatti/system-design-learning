package systemdesign.ratelimiting.slidingwindow;

import static systemdesign.common.Console.title;

import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.FakeClock;
import systemdesign.ratelimiting.common.RateLimiter;
import systemdesign.ratelimiting.tokenbucket.TokenBucketRateLimiter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Demo do sliding window (log e counter), comparado com fixed window e token bucket.
 * Acompanhe a saída junto com docs/ratelimiting/02-rate-limiter-sliding-window.html.
 */
public class SlidingWindowDemo {

    private static final int LIMIT = 5;
    private static final Duration WINDOW = Duration.ofSeconds(10);

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));   // 9,0s em vez de 9.0s
        scenario1_boundaryProblem();
        scenario2_counterApproximation();
        scenario3_memory();
        scenario4_concurrency();
    }

    /**
     * Mesma sequência de requisições nos 4 algoritmos, todos configurados como "5 por 10s".
     * As rajadas ficam perto da virada de janela (t=10s) de propósito.
     */
    static void scenario1_boundaryProblem() {
        title("Cenário 1 — Mesmo tráfego, 4 algoritmos (limite: 5 req / 10 s)");
        FakeClock clock = new FakeClock();
        List<RateLimiter> limiters = List.of(
                new FixedWindowRateLimiter(LIMIT, WINDOW, clock),
                new SlidingWindowLogRateLimiter(LIMIT, WINDOW, clock),
                new SlidingWindowCounterRateLimiter(LIMIT, WINDOW, clock),
                new TokenBucketRateLimiter(LIMIT, LIMIT / (double) WINDOW.toSeconds(), clock)); // 0,5 token/s

        double[][] batches = {   // {instante em s, quantidade de requisições}
                {9.0, 5}, {10.5, 5}, {12.0, 3}, {19.0, 5}, {20.0, 5}
        };

        Map<RateLimiter, List<Double>> allowedAt = new LinkedHashMap<>();
        limiters.forEach(l -> allowedAt.put(l, new ArrayList<>()));

        System.out.printf("  %6s %9s", "t", "enviadas");
        limiters.forEach(l -> System.out.printf(" | %-15s", l.name()));
        System.out.println();

        for (double[] batch : batches) {
            clock.advance(Duration.ofMillis(Math.round((batch[0] - clock.elapsedSeconds()) * 1000)));
            System.out.printf("  %5.1fs %9d", batch[0], (int) batch[1]);
            for (RateLimiter limiter : limiters) {
                int ok = 0;
                for (int i = 0; i < batch[1]; i++) {
                    if (limiter.tryAcquire("alice").allowed()) {
                        ok++;
                        allowedAt.get(limiter).add(batch[0]);
                    }
                }
                System.out.printf(" | %-15s", ok + " liberadas");
            }
            System.out.println();
        }

        System.out.printf("  %16s", "pior janela 10s:");
        for (RateLimiter limiter : limiters) {
            int worst = maxInAnyWindow(allowedAt.get(limiter), WINDOW.toSeconds());
            System.out.printf(" | %-15s", worst + (worst > LIMIT ? " (ESTOUROU)" : " (ok)"));
        }
        System.out.println();
        System.out.print("""
                  » Fixed window liberou 10 entre t=9,0s e t=10,5s: o contador zerou na virada da janela.
                  » Sliding log nunca passa de 5 em NENHUMA janela de 10s: é exato.
                  » Sliding counter passou 1 (6): aproximação, explicada no Cenário 2.
                  » Token bucket também passa de 5: ele limita a TAXA média com rajada, não "N por janela".""".indent(2));
    }

    /** Por que o counter liberou em t=12s se o log negou? */
    static void scenario2_counterApproximation() {
        title("Cenário 2 — A aproximação do sliding counter");
        FakeClock clock = new FakeClock();
        SlidingWindowLogRateLimiter log = new SlidingWindowLogRateLimiter(LIMIT, WINDOW, clock);
        SlidingWindowCounterRateLimiter counter = new SlidingWindowCounterRateLimiter(LIMIT, WINDOW, clock);

        clock.advance(Duration.ofSeconds(9));
        for (int i = 0; i < 5; i++) { log.tryAcquire("bob"); counter.tryAcquire("bob"); }
        System.out.println("  t=  9,0s  bob faz 5 requisições, todas no FINAL da janela [0s, 10s)");

        for (double t : new double[]{10.5, 12.0}) {
            clock.advance(Duration.ofMillis(Math.round((t - clock.elapsedSeconds()) * 1000)));
            SlidingWindowCounterRateLimiter.Snapshot s = counter.snapshot("bob");
            System.out.printf("%n  t=%5.1fs  counter: anterior=%d, atual=%d, decorrido=%.0f%% da janela%n",
                    t, s.previous(), s.current(), s.elapsedFraction() * 100);
            System.out.printf("            estimativa = %d × (1 − %.2f) + %d = %.2f  → cabe +1? %s%n",
                    s.previous(), s.elapsedFraction(), s.current(), s.estimate(),
                    s.estimate() + 1 <= LIMIT ? "sim" : "não");
            Decision dc = counter.tryAcquire("bob");
            Decision dl = log.tryAcquire("bob");
            System.out.printf("            counter -> %s%n", describe(dc));
            System.out.printf("            log     -> %s  (guarda 5 timestamps em t=9,0s; o 1º sai em t=19,0s)%n",
                    describe(dl));
        }
        System.out.print("""

                  » O counter supõe que as 5 da janela anterior se espalharam uniformemente por [0s, 10s).
                    Na verdade estavam todas em 9,0s, ainda dentro dos últimos 10s. Ele subestima e libera 1 a mais.
                  » O erro só aparece com tráfego bem concentrado na borda; com tráfego espalhado, a estimativa é boa.""".indent(2));
    }

    /** Custo de memória: log guarda 1 timestamp por requisição; counter guarda 3 números. */
    static void scenario3_memory() {
        title("Cenário 3 — Memória (limite: 1000 req / 60 s)");
        FakeClock clock = new FakeClock();
        SlidingWindowLogRateLimiter log = new SlidingWindowLogRateLimiter(1000, Duration.ofSeconds(60), clock);
        SlidingWindowCounterRateLimiter counter = new SlidingWindowCounterRateLimiter(1000, Duration.ofSeconds(60), clock);

        for (int i = 0; i < 1000; i++) {
            clock.advance(Duration.ofMillis(50));          // 1000 req em 50 s
            log.tryAcquire("carol");
            counter.tryAcquire("carol");
        }
        int stored = log.storedTimestamps("carol");
        System.out.printf("  Sliding log:     %d timestamps guardados para 1 cliente%n", stored);
        System.out.println("  Sliding counter: 3 números (índice da janela, atual, anterior)");
        System.out.println();
        // Estimativa grosseira na JVM: Long boxed ≈ 16 B + referência ≈ 4-8 B no ArrayDeque.
        long logBytesPerClient = stored * 24L;
        long counterBytesPerClient = 40L;                  // objeto com 3 longs + header
        long clients = 1_000_000;
        System.out.printf("  Para %,d clientes no pior caso:%n", clients);
        System.out.printf("    log     ≈ %,d MB%n", logBytesPerClient * clients / 1_000_000);
        System.out.printf("    counter ≈ %,d MB%n", counterBytesPerClient * clients / 1_000_000);
        System.out.println("  » É por isso que o sliding log quase só aparece com limites baixos ou poucos clientes.");
    }

    /** 8 threads x 25 requisições, tempo congelado: exatamente 50 devem passar. */
    static void scenario4_concurrency() throws InterruptedException {
        title("Cenário 4 — Concorrência (limite 50, 8 threads x 25 requisições)");
        FakeClock clock = new FakeClock();
        clock.advance(Duration.ofSeconds(1));
        for (RateLimiter limiter : List.<RateLimiter>of(
                new SlidingWindowLogRateLimiter(50, WINDOW, clock),
                new SlidingWindowCounterRateLimiter(50, WINDOW, clock))) {
            int allowed = hammer(limiter, 8, 25);
            System.out.printf("  %-16s tentativas: 200 | liberadas: %d -> %s%n", limiter.name(), allowed,
                    allowed == 50 ? "OK" : "ERRO de concorrência!");
        }
    }

    // ---------- helpers ----------

    private static int hammer(RateLimiter limiter, int threads, int perThread) throws InterruptedException {
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        if (limiter.tryAcquire("hot-client").allowed()) allowed.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
        }
        return allowed.get();
    }

    /** Maior quantidade de requisições liberadas em qualquer intervalo [t, t + janela). */
    private static int maxInAnyWindow(List<Double> times, long windowSeconds) {
        int worst = 0;
        for (double start : times) {
            int count = 0;
            for (double t : times) if (t >= start && t < start + windowSeconds) count++;
            worst = Math.max(worst, count);
        }
        return worst;
    }

    private static String describe(Decision d) {
        return d.allowed()
                ? "200 liberada"
                : String.format("429 negada, Retry-After ≈ %.1fs", d.retryAfter().toMillis() / 1000.0);
    }
}
