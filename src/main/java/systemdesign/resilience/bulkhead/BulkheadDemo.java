package systemdesign.resilience.bulkhead;

import static systemdesign.common.Console.title;

import systemdesign.resilience.bulkhead.BulkheadSimulation.Mode;
import systemdesign.resilience.bulkhead.BulkheadSimulation.Phase;
import systemdesign.resilience.bulkhead.BulkheadSimulation.Result;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Demo do bulkhead em 4 cenários. Saída determinística: os cenários 3 e 4 tiram os números de modelos
 * em tempo virtual ({@link BulkheadModels}); as threads reais só conferem limites e totais.
 * Acompanhe a saída junto com docs/resilience/07-bulkhead.html.
 */
public class BulkheadDemo {

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_sizingWithLittlesLaw();
        scenario2_cascadeWithBulkhead();
        scenario3_semaphoreBulkhead();
        scenario4_threadPoolBulkheadTimeouts();
    }

    /** Lei de Little: concorrência = vazão × latência. É assim que se dimensiona o compartimento. */
    static void scenario1_sizingWithLittlesLaw() {
        title("Cenário 1 — Dimensionando com a Lei de Little (concorrência = vazão × latência)");
        record Dep(String name, double perSec, double p99Ms, double timeoutMs) {}
        List<Dep> deps = List.of(
                new Dep("Payments", 20, 150, 2000),
                new Dep("Frete", 50, 80, 1000),
                new Dep("Recomendações", 200, 300, 1000));
        System.out.printf("  %-14s | %7s | %8s | %-17s | %-17s | %s%n",
                "dependência", "req/s", "p99", "concorrência p99", "limite (2× folga)", "se travar até o timeout");
        for (Dep d : deps) {
            double normal = d.perSec() * d.p99Ms() / 1000;
            double hung = d.perSec() * d.timeoutMs() / 1000;
            System.out.printf("  %-14s | %7.0f | %5.0f ms | %17.1f | %17d | %,.0f threads presas%n",
                    d.name(), d.perSec(), d.p99Ms(), normal, (int) Math.ceil(normal * 2), hung);
        }
        System.out.print("""
                » O limite é a concorrência normal com folga. Se a dependência travar, ela prende no máximo
                  esse número de threads, em vez de "vazão × timeout" (40, 50 e 200 aqui).
                » Recomendações precisaria de 120 vagas. Valores altos assim indicam que o timeout de 1 s é
                  generoso demais ou que a chamada deveria ser assíncrona.
                """.indent(2));
    }

    /** Mesmo cenário do exemplo 06: Payments trava entre t=10s e t=40s. */
    static void scenario2_cascadeWithBulkhead() {
        title("Cenário 2 — Falha em cascata: compartilhado × bulkhead × bulkhead + circuit breaker");
        System.out.print("""
                Checkout: 20 threads + fila de 50. /catalog 40 req/s (local), /pay 20 req/s (Payments, timeout 2 s).
                Payments trava entre t=10s e t=40s. Bulkhead: no máximo 5 chamadas simultâneas ao Payments.
                """.indent(2));
        List<Result> results = new ArrayList<>();
        for (Mode m : Mode.values()) results.add(BulkheadSimulation.run(m));

        System.out.printf("%n  %-22s | %-24s | %-37s | %-8s | %s%n", "durante a falha",
                "/catalog ok   p99", "/pay ok / fallback / recusado / erro", "Payments", "threads p/ Payments (máx)");
        for (Result r : results) {
            Phase d = r.during();
            System.out.printf("  %-22s | %5.1f%%  %9s       | %4d / %4d / %4d / %4d            | %8d | %d de 20%n",
                    label(r.mode()), d.catalogOkPct(), ms(d.catalogP99()), d.payOk, d.payFallback, d.payRejected,
                    d.payError, d.paymentsCalls, r.maxPayInFlight());
        }

        System.out.printf("%n  /catalog atendido em até 1 s, por janela de 5 s:%n");
        System.out.printf("  %-8s | %13s | %13s | %18s%n", "janela", label(Mode.SHARED), label(Mode.BULKHEAD), label(Mode.BULKHEAD_AND_BREAKER));
        for (int w = 0; w < results.get(0).catalogOkPerWindow().length; w++) {
            System.out.printf("  %2d–%2d s | %13s | %13s | %18s%s%n", w * 5, w * 5 + 5,
                    pct(results.get(0).catalogOkPerWindow()[w]), pct(results.get(1).catalogOkPerWindow()[w]),
                    pct(results.get(2).catalogOkPerWindow()[w]), w >= 2 && w < 8 ? "   ← Payments travado" : "");
        }
        System.out.println();
        System.out.println("  Disjuntor (bulkhead + breaker):");
        results.get(2).breakerEvents().forEach(e -> System.out.println("    " + e));
        System.out.print("""

                » Só bulkhead: o Payments pode prender no máximo 5 das 20 threads. O /catalog fica intacto, mas
                  cada /pay que entra no compartimento ainda espera 2 s pelo timeout, e os outros são recusados.
                » Bulkhead + breaker: o disjuntor transforma o /pay em fallback instantâneo e poupa o Payments
                  (21 chamadas em vez de 74). Ele abriu em t=14,2s, mais tarde que os 12,4s do exemplo 06: com
                  o bulkhead, passam menos chamadas para o disjuntor medir. É exatamente nesse intervalo, antes
                  de o disjuntor abrir, que o bulkhead está segurando o estrago.
                """.indent(2));
    }

    /** Semáforo: limite de 5, com e sem espera por vaga. Números do modelo; threads reais conferem. */
    static void scenario3_semaphoreBulkhead() throws InterruptedException {
        title("Cenário 3 — Bulkhead por semáforo: 30 chamadas simultâneas, limite 5, dependência de 200 ms");
        for (long maxWait : new long[]{0, 500}) {
            BulkheadModels.SemaphoreResult m = BulkheadModels.semaphore(30, 5, 200, maxWait);
            // as mesmas 30 chamadas com threads de verdade: confere o limite e os totais (o tempo exato varia)
            SemaphoreBulkhead bh = new SemaphoreBulkhead("payments", 5, maxWait);
            AtomicInteger ok = new AtomicInteger(), rejected = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1);
            try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 30; i++) {
                    callers.submit(() -> {
                        go.await();
                        try {
                            bh.execute(() -> { Thread.sleep(200); return "ok"; });
                            ok.incrementAndGet();
                        } catch (BulkheadFullException e) {
                            rejected.incrementAndGet();
                        }
                        return null;
                    });
                }
                go.countDown();
            }
            boolean same = ok.get() == m.ok() && rejected.get() == m.rejected();
            System.out.printf("  espera máx. %3d ms: %2d OK, %2d recusadas | concorrência máx.: %d | chamador mais lento: %d ms"
                            + " | threads reais: limite respeitado %s, mesmos totais %s%n",
                    maxWait, m.ok(), m.rejected(), m.maxConcurrency(), m.slowestCallerMs(),
                    bh.maxObservedConcurrency() <= 5 ? "sim" : "NÃO", same ? "sim" : "NÃO");
        }
        System.out.print("""
                » Sem espera: 5 entram, 25 são recusadas na hora. Com até 500 ms de espera, entram ondas de 5
                  em t = 0, 200 e 400 ms; a onda de 600 ms passaria do limite de espera e é recusada. Quem
                  entrou na última onda esperou 400 ms na fila e respondeu em 600 ms.
                » A concorrência nunca passa de 5, com 30 threads disputando.
                """.indent(2));
    }

    /** Pool dedicado com timeout no chamador: o que acontece com a tarefa depois do timeout? */
    static void scenario4_threadPoolBulkheadTimeouts() throws InterruptedException {
        title("Cenário 4 — Bulkhead por pool: 4 threads + fila de 2, dependência trava 2 s, timeout de 300 ms");
        for (boolean interruptible : new boolean[]{false, true}) {
            BulkheadModels.PoolResult m = BulkheadModels.pool(4, 2, 12, 100, 2000, 300, interruptible);
            // as mesmas 12 chamadas com threads de verdade: confere os totais e o tempo máximo do chamador
            AtomicInteger timeouts = new AtomicInteger(), rejected = new AtomicInteger();
            AtomicLong maxCallerWait = new AtomicLong();
            try (ThreadPoolBulkhead bh = new ThreadPoolBulkhead("payments", 4, 2);
                 ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 12; i++) {
                    Thread.sleep(100);                                    // uma chamada a cada 100 ms
                    callers.submit(() -> {
                        long start = System.nanoTime();
                        try {
                            bh.call(() -> hang(2000, interruptible), Duration.ofMillis(300), true);
                        } catch (TimeoutException e) {
                            timeouts.incrementAndGet();
                        } catch (BulkheadFullException e) {
                            rejected.incrementAndGet();
                        }
                        maxCallerWait.accumulateAndGet((System.nanoTime() - start) / 1_000_000, Math::max);
                        return null;
                    });
                }
            }
            boolean same = timeouts.get() == m.timeouts() && rejected.get() == m.rejected();
            System.out.printf("%n  Tarefa %s interrupção: %d timeouts, %d recusadas | chamador nunca esperou mais que %d ms%n",
                    interruptible ? "QUE RESPONDE a" : "QUE IGNORA a", m.timeouts(), m.rejected(), m.slowestCallerMs());
            for (BulkheadModels.PoolEvent e : m.timeline())
                System.out.printf("    #%02d chega em t=%,5d ms → %-8s em t=%,5d ms (pool ocupado: %d, fila: %d)%n",
                        e.call(), e.arrivalMs(), e.outcome(), e.outcomeAtMs(), e.busy(), e.queued());
            System.out.printf("    threads reais: mesmos totais %s, chamador livre em até 300 ms + 100 ms de folga %s%n",
                    same ? "sim" : "NÃO", maxCallerWait.get() <= 400 ? "sim" : "NÃO");
        }
        System.out.print("""

                » Nos dois casos o chamador fica livre em 300 ms: essa é a vantagem do pool dedicado.
                » Se a tarefa ignora interrupção, cancel(true) não adianta: as 4 threads do compartimento
                  ficam presas 2 s, as 2 tarefas canceladas continuam ocupando a fila até uma thread
                  retirá-las, e as chamadas seguintes são recusadas.
                » Se a tarefa responde a interrupção, o cancel libera a thread e o compartimento se recupera.
                """.indent(2));
    }

    /** Simula uma dependência travada. Se não for interrompível, engole a interrupção (como muita biblioteca). */
    private static String hang(long millis, boolean interruptible) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000;
        boolean interrupted = false;
        while (System.nanoTime() < end) {
            try {
                Thread.sleep(Math.max(1, (end - System.nanoTime()) / 1_000_000));
            } catch (InterruptedException e) {
                if (interruptible) throw e;
                interrupted = true;                                       // ignora e continua esperando
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return "resposta tardia";
    }

    private static String label(Mode m) {
        return switch (m) {
            case SHARED -> "compartilhado";
            case BULKHEAD -> "bulkhead";
            case BULKHEAD_AND_BREAKER -> "bulkhead + breaker";
        };
    }

    private static String pct(double v) {
        return String.format("%.0f%%", v);
    }

    private static String ms(double v) {
        return v >= 1000 ? String.format("%.1f s", v / 1000) : String.format("%.0f ms", v);
    }
}
