package systemdesign.resilience.circuitbreaker;

import static systemdesign.common.Console.title;

import systemdesign.resilience.circuitbreaker.CascadeSimulation.Result;
import systemdesign.resilience.circuitbreaker.CascadeSimulation.WindowStats;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Demo do circuit breaker em 4 cenários.
 * Acompanhe a saída junto com docs/resilience/06-circuit-breaker.html.
 */
public class CircuitBreakerDemo {

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_stateMachine();
        scenario2_cascadingFailure();
        scenario3_lateResult();
        scenario4_halfOpenConcurrency();
    }

    /** Passo a passo pela máquina de estados com um relógio controlado. */
    static void scenario1_stateMachine() {
        title("Cenário 1 — A máquina de estados passo a passo");
        System.out.println("  Config: janela de 10 chamadas, mínimo 5, abre com ≥ 50% de falha, lenta ≥ 1.000 ms,");
        System.out.println("          fica 5.000 ms em OPEN, 2 chamadas de teste em HALF_OPEN");
        long[] now = {0};
        List<String> events = new ArrayList<>();
        CircuitBreaker cb = new CircuitBreaker("payments",
                new CircuitBreaker.Config(10, 5, 0.5, 1000, 5000, 2), () -> now[0], events::add);

        // {instante, duração em ms, sucesso? (1/0)}
        long[][] calls = {
                {0, 40, 1}, {100, 35, 1}, {200, 50, 1}, {300, 45, 1},
                {400, 2000, 0},                  // timeout
                {500, 1500, 1},                  // "sucesso", mas lento: conta como falha
                {600, 2000, 0}, {700, 2000, 0},  // 4ª falha em 8 chamadas = 50% → abre
                {1000, 0, 1}, {2500, 0, 1}, {5600, 0, 1},   // OPEN: rejeitadas sem chamar
                {5800, 2000, 0},                 // 5,1 s depois de abrir → HALF_OPEN: teste falha → OPEN
                {7000, 0, 1},                    // OPEN de novo (desde 5.800 ms)
                {10900, 60, 1}, {11000, 55, 1},  // HALF_OPEN: 2 testes OK → CLOSED
                {11100, 40, 1}
        };
        System.out.printf("%n  %-10s | %-30s | %-16s | %s%n", "t", "chamada", "resultado", "estado depois");
        // Para simplificar, cada chamada é informada no mesmo instante em que começa;
        // a duração só serve para classificar a chamada como lenta.
        for (long[] c : calls) {
            now[0] = c[0];
            CircuitBreaker.State before = cb.state();
            events.clear();
            CircuitBreaker.Permit permit = cb.tryAcquire();
            String what, result;
            if (permit == null) {
                what = "não permitida";
                result = "fallback na hora";
            } else {
                boolean trial = cb.state() == CircuitBreaker.State.HALF_OPEN;
                if (c[2] == 1) permit.onSuccess(c[1]); else permit.onFailure(c[1]);
                what = (trial ? "teste: " : "") + (c[2] == 1 ? "sucesso" : "erro/timeout") + " em " + c[1] + " ms";
                result = c[2] == 1 && c[1] < 1000 ? "OK" : (c[2] == 1 ? "falha (lenta)" : "falha");
            }
            System.out.printf("  %,7d ms | %-30s | %-16s | %s%n", c[0], what, result, cb.state());
            events.forEach(ev -> System.out.println("              ↳ " + ev));
        }
        System.out.printf("  Chamadas barradas pelo disjuntor: %d%n", cb.notPermittedCalls());
    }

    /** Simulação de falha em cascata, sem e com circuit breaker. */
    static void scenario2_cascadingFailure() {
        title("Cenário 2 — Falha em cascata: Payments trava entre t=10s e t=40s");
        System.out.print("""
                Checkout: 20 threads + fila de 50. /catalog (40 req/s, ~10 ms, não depende de ninguém)
                e /pay (20 req/s, chama Payments, timeout de 2 s). O usuário desiste do /catalog após 1 s.
                """.indent(2));
        for (boolean withBreaker : new boolean[]{false, true}) {
            List<String> events = new ArrayList<>();
            Result r = CascadeSimulation.run(withBreaker, events::add);
            System.out.println();
            System.out.println(withBreaker ? "  COM circuit breaker" : "  SEM circuit breaker");
            System.out.printf("  %-8s | %-21s | %-28s | %-5s | %-7s | %-8s%s%n", "janela", "/catalog ok   p99",
                    "/pay ok / fallback / erro", "503", "threads", "Payments", withBreaker ? " | disjuntor" : "");
            for (WindowStats w : r.windows()) {
                String cat = w.catalogTotal() == 0 ? "—" : String.format("%3.0f%%  %8s",
                        100.0 * w.catalogOk() / w.catalogTotal(), ms(w.catalogP99()));
                System.out.printf("  %2d–%2d s  | %-21s | %4d / %4d / %4d          | %5d | %3d/%-3d | %8d%s%n",
                        w.start() / 1000, w.start() / 1000 + 5, cat, w.payOk(), w.payFallback(), w.payError(),
                        w.rejected(), w.maxBusy(), CascadeSimulation.THREADS, w.paymentsCalls(),
                        withBreaker ? " | " + w.breakerState() : "");
            }
            System.out.printf("  Durante a falha: /catalog atendido em até 1 s = %.1f%% | chamadas ao Payments = %,d%n",
                    100.0 * r.catalogOkDuringOutage() / r.catalogTotalDuringOutage(), r.paymentsCallsDuringOutage());
            if (withBreaker) {
                System.out.println("  Transições do disjuntor:");
                events.forEach(e -> System.out.println("    " + e));
            }
        }
        System.out.print("""

                » Sem breaker: /pay segura threads por 2 s; 20 req/s × 2 s = 40 threads, o dobro do pool.
                  O /catalog, que não depende do Payments, cai junto: é a falha em cascata.
                » Com breaker: abre em t=12,4s. Não antes, porque cada falha só aparece quando o timeout de 2 s
                  estoura: o TIMEOUT define a velocidade de detecção. Depois disso, /pay vira fallback instantâneo,
                  as threads ficam livres e o /catalog volta ao normal. O Payments recebe 39 chamadas em vez de 300.
                » O custo: o Payments voltou em t=40s, mas o disjuntor só fechou em t=46s (o teste de t=38,5s
                  ficou pendurado até 40,5s e reabriu). Um openMillis menor recupera antes, mas testa mais.
                """.indent(2));
    }

    /** Um resultado de uma chamada antiga não pode mudar o estado atual. */
    static void scenario3_lateResult() {
        title("Cenário 3 — Resultado atrasado de outro estado é ignorado");
        long[] now = {0};
        List<String> events = new ArrayList<>();
        CircuitBreaker cb = new CircuitBreaker("payments",
                new CircuitBreaker.Config(4, 4, 0.5, 1000, 5000, 1), () -> now[0], events::add);

        CircuitBreaker.Permit slow = cb.tryAcquire();             // começa em CLOSED, vai demorar
        for (int i = 0; i < 4; i++) cb.tryAcquire().onFailure(100);
        System.out.println("  Uma chamada lenta começou em CLOSED; enquanto isso, 4 falhas abriram o disjuntor.");
        events.forEach(e -> System.out.println("    " + e));
        slow.onSuccess(800);                                       // termina agora, com sucesso
        System.out.printf("  A chamada lenta termina com sucesso. Estado: %s%n", cb.state());
        System.out.println("  » O sucesso pertence à geração anterior (CLOSED) e é ignorado. Sem o contador de geração,");
        System.out.println("    ele seria contado no estado atual e poderia distorcer a decisão.");
    }

    /** Em HALF_OPEN, só N chamadas de teste passam, mesmo com 50 threads ao mesmo tempo. */
    static void scenario4_halfOpenConcurrency() throws InterruptedException {
        title("Cenário 4 — 50 threads chegam juntas quando o disjuntor vira HALF_OPEN");
        long[] now = {0};
        List<String> events = java.util.Collections.synchronizedList(new ArrayList<>());
        CircuitBreaker cb = new CircuitBreaker("payments",
                new CircuitBreaker.Config(10, 5, 0.5, 1000, 5000, 3), () -> now[0], events::add);
        for (int i = 0; i < 5; i++) cb.tryAcquire().onFailure(100);   // abre
        now[0] = 6000;                                                 // já pode tentar HALF_OPEN

        AtomicInteger permitted = new AtomicInteger(), denied = new AtomicInteger();
        List<CircuitBreaker.Permit> permits = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(50)) {
            for (int i = 0; i < 50; i++) {
                pool.submit(() -> {
                    go.await();
                    CircuitBreaker.Permit p = cb.tryAcquire();
                    if (p == null) denied.incrementAndGet();
                    else { permitted.incrementAndGet(); permits.add(p); }
                    return null;
                });
            }
            go.countDown();
        }
        System.out.printf("  Liberadas para teste: %d | barradas: %d%n", permitted.get(), denied.get());
        permits.forEach(p -> p.onSuccess(50));
        System.out.printf("  As %d de teste respondem OK → estado: %s%n", permits.size(), cb.state());
        events.forEach(e -> System.out.println("    " + e));
        System.out.println("  » Sem o limite de vagas, as 50 iriam juntas para uma dependência que talvez ainda esteja doente.");
    }

    private static String ms(double v) {
        return v >= 1000 ? String.format("%.1f s", v / 1000) : String.format("%.0f ms", v);
    }
}
