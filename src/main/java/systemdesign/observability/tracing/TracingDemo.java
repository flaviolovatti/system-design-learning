package systemdesign.observability.tracing;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo de tracing distribuído em 8 cenários.
 * Acompanhe a saída junto com docs/observability/56-distributed-tracing.html.
 */
public class TracingDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_oneTrace();
        scenario2_brokenPropagation();
        scenario3_criticalPath();
        scenario4_sampling();
        scenario5_cost();
        scenario6_queues();
        scenario7_clockSkew();
        scenario8_exemplars();
    }

    /** Um /checkout: os spans, o traceparent e a cascata. */
    static void scenario1_oneTrace() {
        title("Cenário 1 — Um pedido, um trace: spans, pais e o cabeçalho traceparent");
        TraceGenerator g = new TraceGenerator(3);
        g.includeAsync = false;
        TraceGenerator.Request r = g.checkout();
        Span gw = r.root();
        Span orders = gw.children.get(0);
        System.out.printf("  traceId %s · %d spans · %.1f ms%n", gw.traceId, r.spans().size(), r.trueDurationUs() / 1000.0);
        System.out.printf("  gateway chama pedidos com:  traceparent: %s%n", gw.traceparent(true));
        System.out.printf("  pedidos chama o estoque com: traceparent: %s%n", orders.traceparent(true));
        System.out.println("                                  versão-traceId-spanId do chamador-flags (01 = amostrado)");
        System.out.println();
        Analysis.waterfall(gw, 40).forEach(l -> System.out.println("  " + l));
        System.out.println("  » Todo span carrega o mesmo traceId; o parentId é o spanId de quem chamou. Juntos, viram a árvore acima.");
    }

    /** Um serviço que não repassa o cabeçalho parte o trace. */
    static void scenario2_brokenPropagation() {
        title("Cenário 2 — Contexto que não propaga: o trace se parte (10 mil /checkout)");
        System.out.printf("  %-28s %16s %22s %22s%n", "", "traces/pedido", "spans no trace raiz", "spans órfãos");
        for (String bad : new String[]{null, "precos", "pedidos"}) {
            TraceGenerator g = new TraceGenerator(5);
            g.includeAsync = false;
            if (bad != null) g.nonPropagating.add(bad);
            long traces = 0, inRoot = 0, total = 0;
            for (int i = 0; i < 10_000; i++) {
                TraceGenerator.Request r = g.checkout();
                traces += r.traceIds().size();
                total += r.spans().size();
                for (Span s : r.spans()) if (s.traceId.equals(r.root().traceId)) inRoot++;
            }
            String label = bad == null ? "todos propagam" : bad + " não propaga";
            System.out.printf("  %-28s %16.1f %21.1f%% %21.1f%%%n", label, traces / 10_000.0, 100.0 * inRoot / total, 100.0 * (total - inRoot) / total);
        }
        System.out.println("  » Se preços não repassa o traceparent, a chamada ao cache vira um trace sozinho, sem pai: ninguém sabe de qual pedido ela era.");
        System.out.println("  » Se o serviço do meio (pedidos) não propaga, o trace do gateway mostra só gateway e pedidos: estoque, preços, pagamento, frete e cache viram 4 traces soltos.");
    }

    /** Qual serviço realmente decide a latência. */
    static void scenario3_criticalPath() {
        title("Cenário 3 — Caminho crítico: quem realmente decide a latência (10 mil /checkout)");
        Map<String, Long> share = new LinkedHashMap<>();
        TraceGenerator g = new TraceGenerator(7);
        g.includeAsync = false;
        long totalUs = 0;
        Map<String, Long> spanTime = new LinkedHashMap<>();
        for (int i = 0; i < 10_000; i++) {
            TraceGenerator.Request r = g.checkout();
            totalUs += r.root().durationUs();
            Analysis.criticalPath(r.root()).forEach((k, v) -> share.merge(k, v, Long::sum));
            for (Span s : r.spans()) spanTime.merge(s.service, s.durationUs(), Long::sum);
        }
        System.out.printf("  %-12s %22s %26s%n", "serviço", "% do caminho crítico", "duração média do span");
        for (Map.Entry<String, Long> e : share.entrySet()) {
            System.out.printf("  %-12s %21.1f%% %23.1f ms%n", e.getKey(), 100.0 * e.getValue() / totalUs, spanTime.get(e.getKey()) / 10_000.0 / 1000);
        }
        for (String s : spanTime.keySet()) if (!share.containsKey(s)) System.out.printf("  %-12s %21.1f%% %23.1f ms%n", s, 0.0, spanTime.get(s) / 10_000.0 / 1000);
        System.out.println();
        System.out.printf("  %-34s %10s %10s%n", "experimento (10 mil /checkout)", "p50", "p99");
        double[][] cases = {{8, 25}, {4, 25}, {8, 12.5}};
        String[] labels = {"como está", "estoque 2× mais rápido", "pagamento 2× mais rápido"};
        for (int c = 0; c < cases.length; c++) {
            TraceGenerator x = new TraceGenerator(7);
            x.includeAsync = false;
            x.inventoryMs = cases[c][0];
            x.paymentMs = cases[c][1];
            List<Long> d = new ArrayList<>();
            for (int i = 0; i < 10_000; i++) d.add(x.checkout().root().durationUs());
            Collections.sort(d);
            System.out.printf("  %-34s %7.1f ms %7.1f ms%n", labels[c], d.get(5_000) / 1000.0, d.get(9_900) / 1000.0);
        }
        System.out.println("  » O estoque roda em paralelo com o pagamento e quase sempre termina antes: acelerá-lo não muda nada.");
        System.out.println("  » Pagamento 2× mais rápido baixa o p50, mas quase não mexe no p99: a cauda é o pagamento lento (+400 a 900 ms), que não depende da mediana.");
        System.out.println("  » A soma das durações dos spans engana; o caminho crítico mostra onde otimizar.");
    }

    /** Head × tail × adaptativa: quantos traces lentos e com erro sobram. */
    static void scenario4_sampling() {
        title("Cenário 4 — Amostragem (100 mil requisições: 90% /home, 9,9% /checkout, 0,1% /admin)");
        TraceGenerator g = new TraceGenerator(11);
        g.includeAsync = false;
        List<TraceGenerator.Request> reqs = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) reqs.add(g.next());
        long slow = reqs.stream().filter(TraceGenerator.Request::slow).count();
        long err = reqs.stream().filter(TraceGenerator.Request::error).count();
        Map<String, Long> perEndpoint = new LinkedHashMap<>();
        for (TraceGenerator.Request r : reqs) perEndpoint.merge(r.endpoint(), 1L, Long::sum);
        System.out.printf("  no total: %,d lentos (> 500 ms) e %,d com erro; por endpoint: %s%n", slow, err, perEndpoint);
        System.out.printf("  %-42s %10s %10s %10s %12s %16s%n", "estratégia", "guardados", "lentos", "com erro", "de /admin", "spans ao coletor");
        Random rnd = new Random(99);
        long totalSpans = reqs.stream().mapToLong(r -> r.spans().size()).sum();
        // head: decide no gateway, antes de saber como a requisição vai terminar
        long[] head = count(reqs, r -> hashFraction(r.root().traceId) < 0.01);
        print("head 1% (decide no início)", head, slow, err, perEndpoint, headSpans(reqs));
        // tail: decide no coletor, com o trace completo
        long[] tail = count(reqs, r -> r.error() || r.slow() || rnd.nextDouble() < 0.01);
        print("tail: erros + lentos + 1% do resto", tail, slow, err, perEndpoint, totalSpans);
        // adaptativa por endpoint: o mesmo orçamento do head, dividido igualmente entre os endpoints
        double budget = 0.01 * reqs.size() / perEndpoint.size();
        Map<String, Double> p = new LinkedHashMap<>();
        perEndpoint.forEach((k, v) -> p.put(k, Math.min(1.0, budget / v)));
        long[] adaptive = count(reqs, r -> hashFraction(r.root().traceId) < p.get(r.endpoint()));
        long adaptiveSpans = reqs.stream().filter(r -> hashFraction(r.root().traceId) < p.get(r.endpoint())).mapToLong(r -> r.spans().size()).sum();
        print("adaptativa: mesmo orçamento por endpoint", adaptive, slow, err, perEndpoint, adaptiveSpans);
        System.out.printf("  probabilidades da adaptativa: %s%n", fmtProbs(p));
        System.out.println("  » Com head 1%, sobra 1 em cada 100 traces lentos ou com erro: justamente os que alguém vai querer abrir.");
        System.out.println("  » O tail guarda todos eles, mas todo span precisa ir ao coletor e esperar a decisão (custo no cenário 5).");
        System.out.println("  » A adaptativa não acha mais erros, mas garante traces dos endpoints raros (/admin) que o 1% quase nunca pega.");
        System.out.println("    Ela guarda menos que o head (768 × 1.049) porque o /admin não tem tráfego para gastar a parte dele do orçamento.");
    }

    /** Bytes por span, por requisição e por dia; memória do tail-based. */
    static void scenario5_cost() {
        title("Cenário 5 — Custo: bytes por span, spans por requisição e a memória do tail-based");
        TraceGenerator g = new TraceGenerator(13);
        Map<String, long[]> per = new LinkedHashMap<>();      // endpoint → {requisições, spans, bytes}
        long late = 0, checkouts = 0;
        double sumSpanTime = 0;
        long n = 50_000, totalSpans = 0, totalBytes = 0;
        for (int i = 0; i < n; i++) {
            TraceGenerator.Request r = g.next();
            long[] a = per.computeIfAbsent(r.endpoint(), k -> new long[3]);
            a[0]++;
            a[1] += r.spans().size();
            for (Span s : r.spans()) {
                a[2] += s.serializedBytes();
                totalBytes += s.serializedBytes();
                // cada span espera no coletor até a decisão: duração do trace + janela de 10 s
                sumSpanTime += r.trueDurationUs() / 1e6 + 10;
            }
            totalSpans += r.spans().size();
            if (r.endpoint().equals("/checkout")) {
                checkouts++;
                for (Span s : r.spans()) if (s.operation.startsWith("consumir") && s.startUs - r.root().endUs > 10_000_000) late++;
            }
        }
        System.out.printf("  %-18s %14s %14s %16s%n", "endpoint", "spans/req", "bytes/span", "bytes/req");
        per.forEach((k, a) -> System.out.printf("  %-18s %14.1f %14.0f %16.0f%n", k, (double) a[1] / a[0], (double) a[2] / a[1], (double) a[2] / a[0]));
        double rps = 2_000, spansPerReq = (double) totalSpans / n, bytesPerSpan = (double) totalBytes / totalSpans;
        double mbps = rps * spansPerReq * bytesPerSpan / 1e6;
        System.out.printf("  a %,.0f req/s: %,.0f spans/s, %.1f MB/s, %.1f TB/dia guardando 100%%; com head 1%%, %.0f GB/dia%n",
                rps, rps * spansPerReq, mbps, mbps * 86_400 / 1e6, mbps * 86_400 / 1e3 * 0.01);
        double buffered = rps * sumSpanTime / n;              // Lei de Little: taxa × tempo médio no buffer
        System.out.printf("  tail-based com janela de 10 s: ~%,.0f spans no buffer do coletor (%.0f MB) só para decidir%n", buffered, buffered * bytesPerSpan / 1e6);
        System.out.printf("  spans do consumidor da fila que chegam depois da janela: %d de %d /checkout (%.2f%%), decididos sem o resto do trace%n",
                late, checkouts, 100.0 * late / checkouts);
        System.out.println("  » O volume cresce com tráfego × spans por requisição: amostrar é obrigatório, a questão é onde decidir.");
    }

    /** Consumidor da fila como filho × como link. */
    static void scenario6_queues() {
        title("Cenário 6 — Filas: o consumidor como filho do publicador × como link (5 mil /checkout)");
        System.out.printf("  %-26s %16s %16s %24s%n", "modelo", "duração p50", "duração p99", "traces > SLO de 1 s");
        for (boolean child : new boolean[]{true, false}) {
            TraceGenerator g = new TraceGenerator(17);
            g.asyncAsChild = child;
            List<Long> d = new ArrayList<>();
            for (int i = 0; i < 5_000; i++) {
                TraceGenerator.Request r = g.checkout();
                long end = r.root().endUs;
                for (Span s : r.spans()) if (s.traceId.equals(r.root().traceId)) end = Math.max(end, s.endUs);
                d.add(end - r.root().startUs);
            }
            Collections.sort(d);
            long over = d.stream().filter(x -> x > 1_000_000).count();
            System.out.printf("  %-26s %13.1f ms %13.1f ms %21.1f%%%n", child ? "filho (mesmo trace)" : "link (trace próprio)", d.get(2_500) / 1000.0, d.get(4_950) / 1000.0, 100.0 * over / d.size());
        }
        System.out.println("  » Como filho, o trace do pedido \"dura\" o tempo que a mensagem ficou na fila: o p50 vai a segundos e o alerta de latência dispara à toa.");
        System.out.println("  » Com link (o OpenTelemetry chama de span link), o consumidor tem o próprio trace e aponta para o publicador. Ver a fila do exemplo 22.");
    }

    /** Relógios desalinhados entre máquinas. */
    static void scenario7_clockSkew() {
        title("Cenário 7 — Clock skew: o filho que \"começa antes\" do pai (10 mil /checkout)");
        Map<String, Long> offsets = Map.of("pagamento-1", -15_000L, "estoque-1", 8_000L, "cache-1", 25_000L, "frete-1", -3_000L);
        System.out.println("  relógios: pagamento −15 ms, estoque +8 ms, cache +25 ms, frete −3 ms (os demais certos)");
        TraceGenerator truth = new TraceGenerator(19), skewed = new TraceGenerator(19);
        truth.includeAsync = skewed.includeAsync = false;
        skewed.hostOffsetUs.putAll(offsets);
        long tracesBad = 0, violations = 0, fixed = 0, after = 0;
        double errSum = 0;
        long errN = 0;
        for (int i = 0; i < 10_000; i++) {
            TraceGenerator.Request t = truth.checkout(), s = skewed.checkout();
            int v = Analysis.skewViolations(s.spans());
            violations += v;
            if (v > 0) tracesBad++;
            fixed += Analysis.fixSkew(s.root());
            after += Analysis.skewViolations(s.spans());
            for (int k = 0; k < s.spans().size(); k++) {
                errSum += Math.abs((s.spans().get(k).startUs - s.root().startUs) - (t.spans().get(k).startUs - t.root().startUs));
                errN++;
            }
        }
        System.out.printf("  traces com filho fora do pai: %,d de 10.000 (%,d spans fora)%n", tracesBad, violations);
        System.out.printf("  depois do ajuste (centralizar o filho no pai): %,d spans deslocados, %d fora; erro médio do início: %.2f ms%n", fixed, after, errSum / errN / 1000);
        System.out.println("  » O cache adiantado 25 ms parece terminar depois do pai (preços), que dura ~4,6 ms. A ordem visual mente; os ids não.");
        System.out.println("  » O ajuste deixa a cascata legível, mas é uma estimativa: não dá para saber a hora real (exemplo 28).");
    }

    /** Do gráfico de latência ao trace que explica a cauda. */
    static void scenario8_exemplars() {
        title("Cenário 8 — Exemplars: do histograma de latência direto para um trace");
        TraceGenerator g = new TraceGenerator(23);
        g.includeAsync = false;
        long[] bounds = {25_000, 50_000, 100_000, 250_000, 500_000, 1_000_000, Long.MAX_VALUE};
        String[] names = {"≤ 25 ms", "≤ 50 ms", "≤ 100 ms", "≤ 250 ms", "≤ 500 ms", "≤ 1 s", "> 1 s"};
        long[] counts = new long[bounds.length];
        TraceGenerator.Request[] exemplar = new TraceGenerator.Request[bounds.length];
        for (int i = 0; i < 20_000; i++) {
            TraceGenerator.Request r = g.checkout();
            int b = 0;
            while (r.root().durationUs() > bounds[b]) b++;
            counts[b]++;
            exemplar[b] = r;                                   // guarda o último trace visto em cada faixa
        }
        System.out.printf("  %-10s %10s   %s%n", "faixa", "pedidos", "exemplar (traceId · o que domina o caminho crítico)");
        for (int b = 0; b < bounds.length; b++) {
            if (counts[b] == 0) continue;
            Span root = exemplar[b].root();
            Map<String, Long> cp = Analysis.criticalPath(root);
            String top = cp.entrySet().stream().max(Map.Entry.comparingByValue()).map(e -> e.getKey() + " " + Math.round(100.0 * e.getValue() / root.durationUs()) + "%").orElse("");
            System.out.printf("  %-10s %,10d   %s… · %s%n", names[b], counts[b], exemplar[b].root().traceId.substring(0, 12), top);
        }
        System.out.println("  » A métrica diz que existe uma cauda acima de 500 ms; o exemplar leva a um trace dela, e o trace diz que é o pagamento.");
        System.out.println("  » É a ponte entre métricas (exemplo 55) e traces: o mesmo traceId vai também nos logs da requisição.");
    }

    // ---------- helpers ----------

    interface Keep {
        boolean test(TraceGenerator.Request r);
    }

    static long[] count(List<TraceGenerator.Request> reqs, Keep keep) {
        long kept = 0, slow = 0, err = 0, admin = 0;
        for (TraceGenerator.Request r : reqs) {
            if (!keep.test(r)) continue;
            kept++;
            if (r.slow()) slow++;
            if (r.error()) err++;
            if (r.endpoint().equals("/admin/relatorio")) admin++;
        }
        return new long[]{kept, slow, err, admin};
    }

    static long headSpans(List<TraceGenerator.Request> reqs) {
        return reqs.stream().filter(r -> hashFraction(r.root().traceId) < 0.01).mapToLong(r -> r.spans().size()).sum();
    }

    static void print(String label, long[] c, long slow, long err, Map<String, Long> per, long spans) {
        System.out.printf("  %-42s %,10d %5d/%-4d %5d/%-4d %6d/%-5d %,16d%n", label, c[0], c[1], slow, c[2], err, c[3], per.get("/admin/relatorio"), spans);
    }

    /** Decisão determinística a partir do traceId, como no TraceIdRatioBased do OpenTelemetry: todos os serviços decidem igual. */
    static double hashFraction(String traceId) {
        return (Long.parseUnsignedLong(traceId.substring(16), 16) >>> 11) / (double) (1L << 53);
    }

    static String fmtProbs(Map<String, Double> p) {
        StringBuilder sb = new StringBuilder();
        p.forEach((k, v) -> sb.append(k).append(" ").append(String.format("%.2f%%", 100 * v)).append("  "));
        return sb.toString().trim();
    }
}
