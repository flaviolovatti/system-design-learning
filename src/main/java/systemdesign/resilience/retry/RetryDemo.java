package systemdesign.resilience.retry;

import static systemdesign.common.Console.title;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * Demo de retry com backoff em 5 cenários.
 * Acompanhe a saída junto com docs/resilience/08-retry-backoff.html.
 */
public class RetryDemo {

    private static final Duration BASE = Duration.ofMillis(100), CAP = Duration.ofSeconds(20);

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_backoffSequences();
        scenario2_thunderingHerd();
        scenario3_retryAmplification();
        scenario4_idempotency();
        scenario5_deadlineAndRetryAfter();
    }

    /** As esperas de cada estratégia para os 8 primeiros retries. */
    static void scenario1_backoffSequences() {
        title("Cenário 1 — Esperas de cada estratégia (base 100 ms, teto 20 s)");
        Map<String, Backoff> strategies = strategies(new Random(1));
        System.out.printf("  %-14s |", "retry nº");
        for (int n = 1; n <= 8; n++) System.out.printf(" %7d", n);
        System.out.println("  | total");
        strategies.forEach((name, b) -> {
            if (name.equals("sem espera")) return;
            System.out.printf("  %-14s |", name);
            Duration prev = Duration.ZERO;
            long sum = 0;
            for (int n = 1; n <= 8; n++) {
                prev = b.next(n, prev);
                sum += prev.toMillis();
                System.out.printf(" %7s", ms(prev.toMillis()));
            }
            System.out.printf("  | %s%n", ms(sum));
        });
        System.out.print("""
                » Exponencial sem jitter: todo cliente espera exatamente o mesmo. Quem falhou junto volta junto.
                » Full jitter: em média espera metade do exponencial, e cada cliente espera um valor diferente.
                """.indent(2));
    }

    /** 1.000 clientes falham juntos. Qual estratégia recupera o sistema? */
    static void scenario2_thunderingHerd() {
        title("Cenário 2 — Efeito manada: 1.000 clientes, servidor fora até t=1s, depois 200 req/s");
        System.out.printf("  até %d tentativas por cliente; acima de %d req a cada 100 ms o servidor responde 503%n%n",
                HerdSimulation.MAX_ATTEMPTS, HerdSimulation.CAPACITY_PER_100MS);
        System.out.printf("  %-14s | %-12s | %-11s | %-20s | %-10s | %s%n",
                "estratégia", "conseguiram", "tentativas", "maior onda após 1 s", "mediana", "último");
        strategies(new Random(42)).forEach((name, b) -> {
            HerdSimulation.Result r = HerdSimulation.run(name, b);
            System.out.printf("  %-14s | %5d / %-4d | %,11d | %,6d (cap. %d)    | %10s | %s%n",
                    name, r.succeeded(), HerdSimulation.CLIENTS, r.totalAttempts(), r.peakPer100ms(),
                    HerdSimulation.CAPACITY_PER_100MS, r.p50Ms() < 0 ? "—" : ms(r.p50Ms()), r.lastMs() < 0 ? "—" : ms(r.lastMs()));
        });
        System.out.print("""
                » Sem espera: as 12 tentativas acabam durante a queda. Ninguém consegue, e foram 12 mil requisições.
                » Fixo e exponencial: os clientes continuam sincronizados. Cada onda tem ~1.000 tentativas para 20
                  vagas; quase todos falham, e muitos esgotam as tentativas.
                » Com jitter, as ondas se desfazem: o servidor recebe um fluxo perto da capacidade e quase todos
                  conseguem, com muito menos trabalho total.
                """.indent(2));
    }

    /** 3 camadas, cada uma com 3 tentativas: quantas chamadas chegam ao serviço quebrado? */
    static void scenario3_retryAmplification() throws Exception {
        title("Cenário 3 — Amplificação: Edge → A → B → C, e C está fora (1.000 requisições de usuário)");
        Predicate<Throwable> retryable = e -> e instanceof ServiceUnavailable;
        List<Variant> variants = List.of(
                new Variant("retry em todas as camadas", true, false),
                new Variant("retry só na borda (Edge)", false, false),
                new Variant("todas + orçamento de 10%", true, true));

        System.out.printf("  %-28s | %-18s | %s%n", "configuração", "chamadas a C", "por requisição");
        for (Variant v : variants) {
            int[] callsToC = {0};
            Retrier.Time noSleep = new FakeTime();
            Callable<String> c = () -> { callsToC[0]++; throw new ServiceUnavailable("C fora"); };
            Callable<String> b = layer("B", c, v, retryable, noSleep);
            Callable<String> a = layer("A", b, v, retryable, noSleep);
            Retrier edge = new Retrier("Edge", new Retrier.Config(3, Backoff.none(), retryable, null,
                    v.budget() ? new RetryBudget(0.1, 10, 10) : null), noSleep, e -> {});
            for (int i = 0; i < 1000; i++) {
                try { edge.execute(a); } catch (ServiceUnavailable expected) { /* o usuário vê o erro */ }
            }
            System.out.printf("  %-28s | %,18d | %.1f×%n", v.name(), callsToC[0], callsToC[0] / 1000.0);
        }
        System.out.print("""
                » 3 × 3 × 3 = 27 chamadas por requisição: o serviço que já estava caído recebe 27× a carga normal.
                » Retry numa camada só (normalmente a mais próxima do usuário, ou a que tem mais contexto) corta para 3×.
                » Com orçamento, cada camada pode repetir no máximo ~10%: a amplificação fica em ~1,4×, mesmo com
                  todas as camadas configuradas com retry. (O saldo inicial de 10 tokens explica o pouco acima de 1,33×.)
                """.indent(2));
    }

    private record Variant(String name, boolean retryAtEveryLayer, boolean budget) {}

    /** Uma camada intermediária: repassa a chamada, com ou sem retry próprio. */
    private static Callable<String> layer(String name, Callable<String> downstream, Variant v,
                                          Predicate<Throwable> retryable, Retrier.Time time) {
        if (!v.retryAtEveryLayer()) return downstream;
        Retrier r = new Retrier(name, new Retrier.Config(3, Backoff.none(), retryable, null,
                v.budget() ? new RetryBudget(0.1, 10, 10) : null), time, e -> {});
        return () -> r.execute(downstream);
    }

    /** Cobrança com resposta perdida: sem chave de idempotência, o retry cobra duas vezes. */
    static void scenario4_idempotency() throws Exception {
        title("Cenário 4 — Idempotência: 1.000 pagamentos, 20% das respostas se perdem na rede");
        for (boolean useKey : new boolean[]{false, true}) {
            PaymentServer server = new PaymentServer(new Random(7));
            Retrier retrier = new Retrier("pay", new Retrier.Config(4, Backoff.fullJitter(BASE, CAP, new Random(3)),
                    e -> e instanceof TimeoutException || e instanceof ServiceUnavailable, null, null),
                    new FakeTime(), e -> {});
            int declined = 0, failed = 0;
            for (int order = 0; order < 1000; order++) {
                String key = useKey ? UUID.randomUUID().toString() : null;   // UMA chave por pedido, reusada nos retries
                int o = order;
                try {
                    retrier.execute(() -> server.charge("pedido-" + o, 100, key));
                } catch (CardDeclined e) {
                    declined++;
                } catch (Exception e) {
                    failed++;
                }
            }
            long duplicated = server.chargesPerOrder().values().stream().filter(n -> n > 1).count();
            long extra = server.chargesPerOrder().values().stream().mapToLong(n -> n - 1).sum();
            System.out.printf("  %s: pedidos cobrados mais de uma vez: %d (%,d cobranças a mais) | recusados: %d | sem sucesso: %d%n",
                    useKey ? "COM chave de idempotência" : "SEM chave de idempotência", duplicated, extra, declined, failed);
            if (useKey) System.out.printf("    respostas devolvidas do registro de idempotência (sem cobrar de novo): %d%n", server.replays());
        }
        System.out.print("""
                » Timeout não diz se a cobrança aconteceu. Sem chave, repetir é apostar que não aconteceu.
                » Com chave (header Idempotency-Key, como na Stripe), o servidor reconhece a repetição e devolve
                  o resultado da primeira vez. O retry fica seguro.
                » "Cartão recusado" não é retentável: repetir não muda a resposta, então é 1 tentativa só.
                """.indent(2));
    }

    /** Deadline total e Retry-After, com relógio falso. */
    static void scenario5_deadlineAndRetryAfter() throws Exception {
        title("Cenário 5 — Deadline e Retry-After");
        Predicate<Throwable> retryable = e -> e instanceof ServiceUnavailable || e instanceof RetryAfterException;

        System.out.println("  a) Exponencial (100, 200, 400, 800 ms…) com deadline de 1 s, servidor sempre fora:");
        List<String> log = new ArrayList<>();
        FakeTime time = new FakeTime();
        Retrier r = new Retrier("exp", new Retrier.Config(10, Backoff.exponential(BASE, CAP), retryable,
                Duration.ofSeconds(1), null), time, log::add);
        try { r.execute(() -> { throw new ServiceUnavailable("503"); }); } catch (ServiceUnavailable e) { /* esperado */ }
        log.forEach(l -> System.out.println("     " + l));

        for (long deadline : new long[]{5000, 1500}) {
            System.out.printf("%n  b) Servidor responde 429 com Retry-After: 2 s, depois aceita. Deadline de %,d ms:%n", deadline);
            log.clear();
            FakeTime t = new FakeTime();
            int[] calls = {0};
            Retrier ra = new Retrier("ra", new Retrier.Config(5, Backoff.fullJitter(BASE, CAP, new Random(1)),
                    retryable, Duration.ofMillis(deadline), null), t, log::add);
            String result;
            try {
                result = ra.execute(() -> {
                    if (calls[0]++ == 0) throw new RetryAfterException("429", Duration.ofSeconds(2));
                    return "OK";
                });
            } catch (RetryAfterException e) {
                result = "falhou rápido";
            }
            log.forEach(l -> System.out.println("     " + l));
            System.out.printf("     resultado: %s em t=%,d ms%n", result, t.nowMillis());
        }
        System.out.print("""
                » O deadline vale para a operação inteira, não para cada tentativa. Se a próxima espera já
                  estoura o prazo, desistir na hora é melhor do que dormir e falhar do mesmo jeito.
                » O Retry-After é uma informação do servidor; o cliente espera pelo menos isso, mesmo que o
                  backoff sugira menos.
                """.indent(2));
    }

    // ---------- peças de apoio ----------

    private static Map<String, Backoff> strategies(Random rng) {
        Map<String, Backoff> m = new java.util.LinkedHashMap<>();
        m.put("sem espera", Backoff.none());
        m.put("fixo 1 s", Backoff.fixed(Duration.ofSeconds(1)));
        m.put("exponencial", Backoff.exponential(BASE, CAP));
        m.put("full jitter", Backoff.fullJitter(BASE, CAP, rng));
        m.put("equal jitter", Backoff.equalJitter(BASE, CAP, rng));
        m.put("decorrelated", Backoff.decorrelatedJitter(BASE, CAP, rng));
        return m;
    }

    static final class ServiceUnavailable extends RuntimeException {
        ServiceUnavailable(String m) { super(m, null, false, false); }
    }

    static final class CardDeclined extends RuntimeException {
        CardDeclined() { super("cartão recusado", null, false, false); }
    }

    /** Relógio falso: sleep só avança o tempo. */
    static final class FakeTime implements Retrier.Time {
        private long now;
        public long nowMillis() { return now; }
        public void sleep(Duration d) { now += d.toMillis(); }
    }

    /**
     * Servidor de pagamentos simulado:
     *  - 5% dos cartões são recusados (erro de negócio, não retentável);
     *  - 10% das chamadas falham ANTES de cobrar (503);
     *  - 20% cobram e depois a resposta se perde (o cliente vê timeout, mas o dinheiro saiu).
     */
    static final class PaymentServer {
        private final Random rng;
        private final Map<String, Integer> charges = new HashMap<>();
        private final Map<String, String> idempotency = new HashMap<>();   // chave → recibo
        private int replays;

        PaymentServer(Random rng) { this.rng = rng; }

        String charge(String orderId, int amount, String idempotencyKey) throws TimeoutException {
            if (idempotencyKey != null && idempotency.containsKey(idempotencyKey)) {
                replays++;
                return idempotency.get(idempotencyKey);                     // repetição: devolve o mesmo recibo
            }
            double roll = rng.nextDouble();
            if (roll < 0.05) throw new CardDeclined();
            if (roll < 0.15) throw new ServiceUnavailable("503 antes de cobrar");
            charges.merge(orderId, 1, Integer::sum);                         // o dinheiro sai aqui
            String receipt = "recibo-" + orderId + "-" + charges.get(orderId);
            if (idempotencyKey != null) idempotency.put(idempotencyKey, receipt);
            if (rng.nextDouble() < 0.20) throw new TimeoutException("resposta perdida");
            return receipt;
        }

        Map<String, Integer> chargesPerOrder() { return charges; }

        int replays() { return replays; }
    }

    private static String ms(long v) {
        return v >= 1000 ? String.format("%.1f s", v / 1000.0) : v + " ms";
    }
}
