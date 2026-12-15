package systemdesign.casestudies.payments;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Estudo de caso: sistema de pagamentos, em 8 cenários.
 * Acompanhe a saída junto com docs/casestudies/41-payment-system.html.
 */
public class PaymentsDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_ledger();
        scenario2_money();
        scenario3_retries();
        scenario4_clientIdempotency();
        scenario5_webhooks();
        scenario6_reconciliation();
        scenario7_wallet();
        scenario8_sagaRefunds();
    }

    /** Partidas dobradas: cada transação soma zero, o livro só cresce, estorno é uma transação nova. */
    static void scenario1_ledger() {
        title("Cenário 1 — Livro-razão com partidas dobradas: uma venda de R$ 100,00");
        Ledger l = new Ledger();
        long price = 10_000, fee = Money.percent(price, 290) + 39;    // 2,90% + R$ 0,39
        l.post("venda:p1", "venda do pedido p1",
                new Ledger.Posting("provedor:a-receber", price - fee),
                new Ledger.Posting("despesa:taxas", fee),
                new Ledger.Posting("loja:vendas", -price));
        System.out.println("  venda: provedor:a-receber +" + Money.fmt(price - fee) + " · despesa:taxas +" + Money.fmt(fee) + " · loja:vendas " + Money.fmt(-price));
        l.post("repasse:p1", "provedor repassa",
                new Ledger.Posting("banco:conta", price - fee),
                new Ledger.Posting("provedor:a-receber", -(price - fee)));
        System.out.println("  repasse D+30: banco:conta +" + Money.fmt(price - fee) + " · provedor:a-receber " + Money.fmt(-(price - fee)));
        l.reverse("venda:p1", "estorno:p1", "cliente devolveu");
        System.out.println("  estorno = transação nova com os sinais trocados; a venda original continua no livro");
        System.out.println("  saldos: " + fmtBalances(l.balances()));
        try {
            l.post("erro:1", "lançamento torto", new Ledger.Posting("banco:conta", 5_000), new Ledger.Posting("loja:vendas", -4_999));
        } catch (IllegalArgumentException e) {
            System.out.println("  lançamento de +50,00 / −49,99: RECUSADO (" + e.getMessage() + ")");
        }
        boolean dup = l.post("repasse:p1", "repasse repetido", new Ledger.Posting("banco:conta", 1), new Ledger.Posting("x", -1));
        System.out.println("  relançar \"repasse:p1\": " + (dup ? "duplicou!" : "ignorado (o id da transação já existe)"));

        Ledger big = new Ledger();
        Random rnd = new Random(1);
        String[] accounts = {"banco:conta", "provedor:a-receber", "loja:vendas", "despesa:taxas", "cliente:carteira", "reembolsos"};
        for (int i = 0; i < 10_000; i++) {
            String from = accounts[rnd.nextInt(accounts.length)], to = accounts[rnd.nextInt(accounts.length)];
            long v = 1 + rnd.nextInt(100_000);
            big.post("tx:" + i, "aleatória", new Ledger.Posting(to, v), new Ledger.Posting(from, -v));
            if (i % 7 == 0) big.reverse("tx:" + (i / 2), "rev:" + i, "estorno");
        }
        boolean cacheOk = true;
        for (String a : accounts) cacheOk &= big.balance(a) == big.balanceFromJournal(a);
        System.out.printf("  %,d transações aleatórias + %,d estornos: soma de todos os saldos = %s · saldos em cache = soma do diário: %s%n",
                10_000, big.journal().size() - 10_000, Money.fmt(big.totalOfAllBalances()), cacheOk ? "sim" : "NÃO");
        System.out.println("  » Dinheiro não aparece nem some: só muda de conta. Se a soma não der zero, há um bug, e ele aparece na hora.");
    }

    /** Por que centavos inteiros. */
    static void scenario2_money() {
        title("Cenário 2 — Dinheiro em double × centavos em long");
        double d = 0;
        for (int i = 0; i < 10; i++) d += 0.1;
        System.out.printf("  0,1 somado 10 vezes em double: %.17f (== 1,0? %s)%n", d, d == 1.0 ? "sim" : "não");
        double total = 0;
        long cents = 0;
        for (int i = 0; i < 1_000_000; i++) { total += 0.10; cents += 10; }
        System.out.printf("  1 milhão de cobranças de R$ 0,10: double = %.10f · long = %s%n", total, Money.fmt(cents));
        double tax = 19.99 * 0.0290;
        System.out.printf("  taxa de 2,90%% sobre R$ 19,99 em double: %.17f → arredondar para quanto?%n", tax);
        System.out.printf("  em centavos: percent(1.999, 290 pb) = %d centavos (regra explícita: meio para cima)%n", Money.percent(1_999, 290));
        long[] parts = Money.split(10_000, 3);
        long naive = 3 * (10_000 / 3);
        System.out.printf("  dividir R$ 100,00 em 3: ingênuo 3 × %s = %s (some 1 centavo) · maiores restos: %s + %s + %s = %s%n",
                Money.fmt(10_000 / 3), Money.fmt(naive), Money.fmt(parts[0]), Money.fmt(parts[1]), Money.fmt(parts[2]), Money.fmt(parts[0] + parts[1] + parts[2]));
        System.out.println("  » Some e subtraia em inteiros; para dividir, escolha a regra de arredondamento e garanta que as partes somem o total.");
    }

    /** O timeout depois da cobrança: o que cada estratégia faz com ele. */
    static void scenario3_retries() {
        title("Cenário 3 — Timeout depois da cobrança (10.000 pagamentos, 5% das respostas se perdem, 2% recusados, até 3 tentativas)");
        System.out.printf("  %-34s %10s %14s %12s %14s %12s%n", "estratégia", "cobranças", "cobrados 2×+", "a mais", "status errado", "chamadas");
        for (PaymentService.Strategy s : PaymentService.Strategy.values()) {
            Provider prov = new Provider(42, 0.05, 0.02);
            Ledger l = new Ledger();
            PaymentService svc = new PaymentService(prov, l, s, 3);
            long[] amounts = amounts(10_000, 7);
            for (int i = 0; i < amounts.length; i++) svc.pay("chk-" + i, "p" + i, amounts[i]);
            Map<String, Integer> chargesPerOrder = new HashMap<>();
            Map<String, Long> chargedPerOrder = new HashMap<>();
            for (Provider.Charge c : prov.charges) {
                chargesPerOrder.merge(c.reference(), 1, Integer::sum);
                chargedPerOrder.merge(c.reference(), c.cents(), Long::sum);
            }
            int doubles = 0;
            long excess = 0;
            for (int i = 0; i < amounts.length; i++) {
                int n = chargesPerOrder.getOrDefault("p" + i, 0);
                if (n > 1) { doubles++; excess += (long) (n - 1) * amounts[i]; }
            }
            int wrong = 0;   // o que NÓS registramos difere do que o provedor cobrou
            for (int i = 0; i < amounts.length; i++) {
                boolean charged = chargesPerOrder.containsKey("p" + i);
                boolean booked = l.has("venda:p" + i);
                if (charged != booked) wrong++;
            }
            System.out.printf("  %-34s %,10d %,14d %12s %,14d %,12d%n", label(s), prov.charges.size(), doubles, Money.fmt(excess), wrong, prov.calls);
            System.out.printf("      estados finais: %s%n", new java.util.TreeMap<>(svc.finalStates));
        }
        System.out.println("  status errado = cobrado no provedor e não registrado por nós (ou o contrário)");
        System.out.println("  » Timeout não é recusa: o cartão pode ter sido cobrado. Tentar de novo sem chave cobra duas vezes.");
        System.out.println("  » Com chave de idempotência, o provedor devolve a mesma resposta em vez de cobrar de novo.");
        System.out.println("  » Consultar pela referência resolve o DESCONHECIDO pela verdade do provedor, e funciona mesmo sem idempotência do lado dele.");
    }

    /** Idempotência do nosso lado: o mesmo checkout enviado duas vezes. */
    static void scenario4_clientIdempotency() {
        title("Cenário 4 — Duplo clique: 1.000 checkouts, cada um enviado 2 vezes");
        Provider prov = new Provider(5, 0, 0);
        PaymentService svc = new PaymentService(prov, new Ledger(), PaymentService.Strategy.QUERY_THEN_RETRY, 3);
        int replays = 0;
        for (int i = 0; i < 1_000; i++) {
            svc.pay("chk-" + i, "p" + i, 5_000);
            if (svc.pay("chk-" + i, "p" + i, 5_000).replayed()) replays++;
        }
        Provider prov2 = new Provider(5, 0, 0);
        PaymentService noKey = new PaymentService(prov2, new Ledger(), PaymentService.Strategy.QUERY_THEN_RETRY, 3);
        for (int i = 0; i < 1_000; i++) {
            noKey.pay("chk-" + i + "-a", "p" + i + "-a", 5_000);      // o app gera um id novo a cada envio
            noKey.pay("chk-" + i + "-b", "p" + i + "-b", 5_000);
        }
        System.out.printf("  chave gerada no app e reenviada: %,d cobranças · %,d respostas devolvidas do registro (sem chamar o provedor)%n", prov.charges.size(), replays);
        System.out.printf("  id novo a cada envio:           %,d cobranças (%,d clientes pagaram duas vezes)%n", prov2.charges.size(), prov2.charges.size() - 1_000);
        System.out.println("  » A chave nasce no cliente, antes do primeiro envio, e viaja em todos os reenvios. Gerada no servidor, ela não protege nada.");
    }

    /** Webhooks fora de ordem e duplicados. */
    static void scenario5_webhooks() {
        title("Cenário 5 — Webhooks: 2.000 pagamentos, eventos duplicados (15%) e fora de ordem (25%)");
        Random rnd = new Random(9);
        List<Webhooks.Event> events = new ArrayList<>();
        Map<String, Webhooks.Type> truth = new HashMap<>();
        int ev = 0;
        for (int i = 0; i < 2_000; i++) {
            String p = "p" + i;
            List<Webhooks.Event> mine = new ArrayList<>();
            mine.add(new Webhooks.Event("ev" + (++ev), p, Webhooks.Type.AUTORIZADO, 5_000));
            mine.add(new Webhooks.Event("ev" + (++ev), p, Webhooks.Type.CAPTURADO, 5_000));
            Webhooks.Type last = Webhooks.Type.CAPTURADO;
            if (rnd.nextInt(10) == 0) { mine.add(new Webhooks.Event("ev" + (++ev), p, Webhooks.Type.REEMBOLSADO, 5_000)); last = Webhooks.Type.REEMBOLSADO; }
            truth.put(p, last);
            List<Webhooks.Event> delivered = new ArrayList<>(mine);
            for (Webhooks.Event e : mine) if (rnd.nextDouble() < 0.15) delivered.add(e);            // reentrega
            for (int k = 0; k + 1 < delivered.size(); k++) if (rnd.nextDouble() < 0.25) Collections.swap(delivered, k, k + 1);
            events.addAll(delivered);
        }
        Webhooks.Naive naive = new Webhooks.Naive();
        Webhooks.Correct correct = new Webhooks.Correct();
        for (Webhooks.Event e : events) { naive.handle(e); correct.handle(e); }
        int wrongN = 0, wrongC = 0, doubleRefundN = 0, doubleRefundC = 0;
        for (Map.Entry<String, Webhooks.Type> t : truth.entrySet()) {
            if (naive.state(t.getKey()) != t.getValue()) wrongN++;
            if (correct.state(t.getKey()) != t.getValue()) wrongC++;
            if (naive.refundsBooked(t.getKey()) > 1) doubleRefundN++;
            if (correct.refundsBooked(t.getKey()) > 1) doubleRefundC++;
        }
        long refunded = truth.values().stream().filter(v -> v == Webhooks.Type.REEMBOLSADO).count();
        System.out.printf("  %,d eventos entregues para %,d pagamentos (%,d reembolsados de verdade)%n", events.size(), truth.size(), refunded);
        System.out.printf("  ingênuo (último evento vence):  %,d pagamentos no estado errado · %,d reembolsados 2 vezes%n", wrongN, doubleRefundN);
        System.out.printf("  dedup + estado só avança:       %,d no estado errado · %,d reembolsados 2 vezes (%,d duplicatas e %,d eventos atrasados ignorados)%n",
                wrongC, doubleRefundC, correct.duplicatesIgnored, correct.staleIgnored);
        System.out.println("  » Webhook é entrega pelo menos uma vez, sem ordem. Guarde o id do evento e deixe a máquina de estados recusar o que volta no tempo.");
    }

    /** O extrato do provedor contra o nosso livro. */
    static void scenario6_reconciliation() {
        title("Cenário 6 — Conciliação diária: 10.000 pagamentos com \"timeout = falha\" e divergências injetadas");
        Provider prov = new Provider(77, 0.001, 0.02);
        Ledger l = new Ledger();
        PaymentService svc = new PaymentService(prov, l, PaymentService.Strategy.TIMEOUT_IS_FAILURE, 1);
        long[] amounts = amounts(10_000, 3);
        for (int i = 0; i < amounts.length; i++) svc.pay("chk-" + i, "p" + i, amounts[i]);
        Map<String, Long> ours = new HashMap<>();
        for (Ledger.Transaction t : l.journal()) if (t.id().startsWith("venda:")) ours.put(t.id().substring(6), t.postings().get(0).cents());
        prov.tamper(100, prov.charges.get(100).cents() + 1);           // provedor cobrou 1 centavo a mais
        prov.tamper(2_000, prov.charges.get(2_000).cents() - 500);
        prov.tamper(5_000, prov.charges.get(5_000).cents() * 2);
        ours.put("p-fantasma-1", 12_345L);                                // bug nosso: registramos sem cobrar
        ours.put("p-fantasma-2", 990L);
        List<Reconciliation.Diff> diffs = Reconciliation.run(ours, prov.statement());
        Map<String, Integer> byKind = new HashMap<>();
        Map<String, Long> netByKind = new HashMap<>();
        for (Reconciliation.Diff d : diffs) {
            byKind.merge(d.kind(), 1, Integer::sum);
            netByKind.merge(d.kind(), d.theirsCents() - d.oursCents(), Long::sum);
        }
        System.out.printf("  extrato do provedor: %,d cobranças · nosso livro: %,d vendas%n", prov.charges.size(), ours.size());
        for (Map.Entry<String, Integer> e : byKind.entrySet())
            System.out.printf("    %-46s %3d   diferença %s%n", e.getKey(), e.getValue(), Money.fmt(netByKind.get(e.getKey())));
        System.out.println("  primeiros casos:");
        diffs.stream().limit(4).forEach(d -> System.out.printf("    %-14s %-46s nosso %-12s provedor %s%n", d.reference(), d.kind(), Money.fmt(d.oursCents()), Money.fmt(d.theirsCents())));
        System.out.println("  » \"Cobrado sem registro\" são os timeouts tratados como falha: o cliente pagou e não recebeu o pedido.");
        System.out.println("  » A conciliação acha tudo, mas um dia depois. Idempotência e consulta evitam; conciliação prova que evitaram.");
    }

    /** Dois saques concorrentes na mesma carteira. */
    static void scenario7_wallet() {
        title("Cenário 7 — Carteira: 10.000 pares de saques concorrentes (saldo R$ 50–150, saques R$ 30–100)");
        System.out.printf("  %-36s %12s %16s %16s %10s %10s%n", "estratégia", "os dois pagos", "pago", "debitado", "negativos", "releituras");
        for (Wallet.Mode m : Wallet.Mode.values()) {
            Wallet.Stats s = Wallet.run(m, 10_000, 21);
            System.out.printf("  %-36s %,12d %16s %16s %,10d %,10d%n", walletLabel(m), s.bothPaid(), Money.fmt(s.paidOutCents()), Money.fmt(s.debitedCents()), s.overdrafts(), s.retries());
            if (s.createdFromNothing() != 0) System.out.printf("      → %s pagos sem sair de saldo nenhum (lost update)%n", Money.fmt(s.createdFromNothing()));
        }
        System.out.println("  » Ler, conferir e gravar em passos separados deixa os dois saques passarem. A conferência e a gravação precisam ser atômicas.");
    }

    /** A saga do pedido devolvendo o dinheiro com estorno, uma vez só. */
    static void scenario8_sagaRefunds() {
        title("Cenário 8 — Saga do pedido: 1.000 pedidos, a entrega falha em 8%, a compensação roda 2 vezes");
        Ledger l = new Ledger();
        Random rnd = new Random(13);
        int failed = 0, compensationRuns = 0, refundsBooked = 0;
        long shippedValue = 0;
        for (int i = 0; i < 1_000; i++) {
            long v = 2_000 + rnd.nextInt(20_000);
            l.post("venda:p" + i, "venda", new Ledger.Posting("provedor:a-receber", v), new Ledger.Posting("loja:vendas", -v));
            if (rnd.nextInt(100) < 8) {
                failed++;
                for (int run = 0; run < 2; run++) {                        // a compensação é reexecutada (crash, retry da saga)
                    compensationRuns++;
                    if (l.reverse("venda:p" + i, "estorno:p" + i, "entrega falhou")) refundsBooked++;
                }
            } else shippedValue += v;
        }
        System.out.printf("  %,d entregas falharam · %,d execuções da compensação · %,d estornos lançados%n", failed, compensationRuns, refundsBooked);
        System.out.printf("  loja:vendas = %s · valor dos pedidos entregues = %s · soma de todos os saldos = %s%n",
                Money.fmt(-l.balance("loja:vendas")), Money.fmt(shippedValue), Money.fmt(l.totalOfAllBalances()));
        System.out.println("  » O estorno tem id derivado do pedido (\"estorno:p17\"): rodar a compensação de novo não devolve o dinheiro duas vezes.");
    }

    // ---------- helpers ----------

    static long[] amounts(int n, long seed) {
        Random r = new Random(seed);
        long[] a = new long[n];
        for (int i = 0; i < n; i++) a[i] = 1_000 + r.nextInt(49_001);        // R$ 10 a R$ 500
        return a;
    }

    static String label(PaymentService.Strategy s) {
        return switch (s) {
            case TIMEOUT_IS_FAILURE -> "timeout = falha";
            case RETRY_WITHOUT_KEY -> "retry sem chave";
            case RETRY_WITH_KEY -> "retry com chave de idempotência";
            case QUERY_THEN_RETRY -> "consulta e só então retry (com chave)";
        };
    }

    static String walletLabel(Wallet.Mode m) {
        return switch (m) {
            case READ_MODIFY_WRITE -> "ler, conferir, gravar saldo";
            case LEDGER_WITHOUT_LOCK -> "livro-razão sem lock";
            case ROW_LOCK -> "SELECT ... FOR UPDATE";
            case VERSION_CHECK -> "versão na linha (otimista)";
        };
    }

    static String fmtBalances(Map<String, Long> b) {
        StringBuilder sb = new StringBuilder();
        b.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> sb.append(e.getKey()).append(" ").append(Money.fmt(e.getValue())).append(" · "));
        return sb.length() > 3 ? sb.substring(0, sb.length() - 3) : "";
    }
}
