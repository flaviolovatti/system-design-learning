package systemdesign.ratelimiting.leakybucket;

import static systemdesign.common.Console.title;

import systemdesign.ratelimiting.common.ApiGateway.Request;
import systemdesign.ratelimiting.common.ApiGateway.Response;
import systemdesign.ratelimiting.common.Decision;
import systemdesign.ratelimiting.common.FakeClock;
import systemdesign.ratelimiting.tokenbucket.TokenBucketRateLimiter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Demo do leaky bucket nas duas formas: medidor (meter) e fila (shaper).
 * Acompanhe a saída junto com docs/ratelimiting/03-rate-limiter-leaky-bucket.html.
 */
public class LeakyBucketDemo {

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_burstShaping();
        scenario2_meterEqualsTokenBucket();
        scenario3_sustainedOverload();
        scenario4_realThreads();
    }

    /** Rajada de 8 em t=0. Capacidade 5, vazão 2/s. O que o backend vê em cada caso? */
    static void scenario1_burstShaping() {
        title("Cenário 1 — Rajada de 8 requisições em t=0 (capacidade 5, vazão 2 req/s)");
        FakeClock clock = new FakeClock();
        TokenBucketRateLimiter tokenBucket = new TokenBucketRateLimiter(5, 2.0, clock);
        LeakyBucketMeter meter = new LeakyBucketMeter(5, 2.0, clock);
        LeakyBucketQueue queue = new LeakyBucketQueue(5, 2.0, clock);

        System.out.printf("  %-5s | %-13s | %-13s | %s%n", "req", "Token bucket", "Leaky meter", "Leaky queue");
        List<Double> queueArrivals = new ArrayList<>();
        int tbOk = 0;
        for (int i = 1; i <= 8; i++) {
            Decision tb = tokenBucket.tryAcquire("alice");
            Decision lm = meter.tryAcquire("alice");
            LeakyBucketQueue.Admission q = queue.offer("alice");
            if (tb.allowed()) tbOk++;
            if (q.accepted()) queueArrivals.add(q.delay().toMillis() / 1000.0);
            System.out.printf("  #%-4d | %-13s | %-13s | %s%n", i,
                    tb.allowed() ? "200 agora" : "429",
                    lm.allowed() ? "200 agora" : "429",
                    q.accepted()
                            ? String.format("200 em %.1fs (fila: %d)", q.delay().toMillis() / 1000.0, q.waiting())
                            : "429 (fila cheia)");
        }

        System.out.println();
        System.out.println("  Chegadas no backend (cada █ = 1 requisição):");
        System.out.printf("    token bucket / meter  t=0,0s %s  ← pico de %d de uma vez%n", "█".repeat(tbOk), tbOk);
        StringBuilder sb = new StringBuilder();
        for (double t : queueArrivals) sb.append(String.format("t=%.1fs █  ", t));
        System.out.println("    leaky queue           " + sb.toString().trim());
        System.out.print("""
                » Meter e token bucket decidem igual: 5 passam, 3 são rejeitadas, e as 5 chegam juntas no backend.
                » A queue aceita 6 (1 sai direto + 5 esperam) e entrega 1 a cada 0,5s: o backend nunca vê pico.
                """.indent(2));
    }

    /** 500 requisições com intervalos aleatórios: meter e token bucket decidem igual em todas? */
    static void scenario2_meterEqualsTokenBucket() {
        title("Cenário 2 — Meter ≡ token bucket (500 requisições aleatórias)");
        FakeClock clock = new FakeClock();
        TokenBucketRateLimiter tokenBucket = new TokenBucketRateLimiter(10, 3.0, clock);
        LeakyBucketMeter meter = new LeakyBucketMeter(10, 3.0, clock);
        Random random = new Random(42);

        int allowed = 0, mismatches = 0;
        for (int i = 0; i < 500; i++) {
            clock.advance(Duration.ofMillis(random.nextInt(600)));   // média de 300 ms ≈ 3,3 req/s
            boolean tb = tokenBucket.tryAcquire("bob").allowed();
            boolean lm = meter.tryAcquire("bob").allowed();
            if (tb != lm) mismatches++;
            if (lm) allowed++;
        }
        System.out.printf("  Liberadas: %d de 500 | decisões diferentes: %d%n", allowed, mismatches);
        System.out.print("""
                » tokens = capacidade − nível. Um balde que esvazia (tokens) é o mesmo que um que enche (água).
                » Por isso "leaky bucket" e "token bucket" aparecem como sinônimos em muitos textos.
                  A diferença real só aparece quando o leaky bucket é uma FILA (Cenários 1 e 3).
                """.indent(2));
    }

    /** Cliente manda 4 req/s por 6s, o dobro da vazão. Meter corta; queue atrasa e depois corta. */
    static void scenario3_sustainedOverload() {
        title("Cenário 3 — Sobrecarga contínua: 4 req/s com vazão de 2 req/s (capacidade 5)");
        FakeClock clock = new FakeClock();
        LeakyBucketMeter meter = new LeakyBucketMeter(5, 2.0, clock);
        LeakyBucketQueue queue = new LeakyBucketQueue(5, 2.0, clock);

        System.out.printf("  %-10s | %-20s | %s%n", "segundo", "Leaky meter", "Leaky queue");
        for (int second = 0; second < 6; second++) {
            int mOk = 0, mNo = 0, qOk = 0, qNo = 0;
            long maxDelay = 0;
            for (int i = 0; i < 4; i++) {
                if (meter.tryAcquire("carol").allowed()) mOk++; else mNo++;
                LeakyBucketQueue.Admission a = queue.offer("carol");
                if (a.accepted()) { qOk++; maxDelay = Math.max(maxDelay, a.delay().toMillis()); } else qNo++;
                clock.advance(Duration.ofMillis(250));
            }
            System.out.printf("  [%d s, %d s) | %-20s | %d ok, %d rejeitadas, espera máx. %,d ms%n",
                    second, second + 1, mOk + " ok, " + mNo + " rejeitadas", qOk, qNo, maxDelay);
        }
        System.out.print("""
                » No começo os dois absorvem a rajada. Depois ambos estabilizam em ~2 ok/s: a vazão é a mesma.
                » A diferença é a experiência: na queue, quem passa espera até ~2,5s (fila cheia × 0,5s).
                  Uma fila grande demais só transforma 429 em timeout. Mantenha-a pequena.
                """.indent(2));
    }

    /** ShapingGateway de verdade: threads, relógio real e agendamento. O backend mede os intervalos. */
    static void scenario4_realThreads() throws Exception {
        title("Cenário 4 — Threads reais: 12 requisições simultâneas, fila de 10, vazão 5 req/s");
        // As 12 threads chamam o gateway de verdade, ao mesmo tempo (testa a sincronização do offer).
        // O relógio da fila fica parado em t=0 (todas "chegam no mesmo instante") e o agendador espera
        // o atraso calculado. Imprimimos o horário PLANEJADO de cada saída (cabeçalho X-Queued-Ms),
        // que não depende do escalonador nem do relógio de parede: a saída é a mesma em toda execução.
        FakeClock frozen = new FakeClock();
        List<String> backendCalls = Collections.synchronizedList(new ArrayList<>());

        List<CompletableFuture<Response>> responses = Collections.synchronizedList(new ArrayList<>());
        try (ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
             ExecutorService clients = Executors.newFixedThreadPool(12)) {

            ShapingGateway gateway = new ShapingGateway(
                    new LeakyBucketQueue(10, 5.0, frozen), scheduler,
                    req -> { backendCalls.add(req.clientId()); return "OK"; });

            CountDownLatch go = new CountDownLatch(1);
            for (int i = 0; i < 12; i++) {
                clients.submit(() -> {
                    go.await();
                    responses.add(gateway.handle(new Request("dave", "/report")));
                    return null;
                });
            }
            go.countDown();
            clients.shutdown();
            clients.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
            CompletableFuture.allOf(responses.toArray(CompletableFuture[]::new)).join();
        }

        long ok = responses.stream().filter(f -> f.join().status() == 200).count();
        System.out.printf("  Respostas: %d × 200, %d × 429 | chamadas que chegaram ao backend: %d%n",
                ok, responses.size() - ok, backendCalls.size());
        List<Long> planned = new ArrayList<>();
        for (CompletableFuture<Response> f : responses) {
            Response r = f.join();
            if (r.status() == 200) planned.add(Long.parseLong(r.headers().get("X-Queued-Ms")));
        }
        Collections.sort(planned);
        System.out.println("  Saída planejada para o backend (ms depois da rajada) e intervalo para a anterior:");
        for (int i = 0; i < planned.size(); i++) {
            String gap = i == 0 ? "" : String.format("  (+%d ms)", planned.get(i) - planned.get(i - 1));
            System.out.printf("    %5d ms%s%n", planned.get(i), gap);
        }
        System.out.println("  » Intervalos de exatamente 200 ms (1 / 5 req/s), mesmo com as 12 chegando no mesmo instante.");
        System.out.println("    Numa execução real, o agendador do sistema acrescenta alguns ms de variação em cada saída.");
    }
}
