package systemdesign.observability.tracing;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Gera requisições sobre uma árvore de serviços simulada e os spans que cada uma produziria.
 *
 *   /checkout:  gateway → pedidos → { estoque ∥ preços → cache ∥ pagamento } → frete
 *               e, depois da resposta, pedidos publica "pedido.criado" numa fila que o serviço
 *               de notificações consome segundos depois.
 *   /home:      gateway → catálogo → { cache ∥ recomendações }
 *   /admin/relatorio: gateway → relatórios → banco (consulta pesada)
 *
 * Latências são log-normais em torno de uma mediana. O pagamento fica lento (+400 a 900 ms) em 2% das
 * vezes e falha em 1%. Tudo é determinístico para uma semente.
 *
 * Opções: serviços que NÃO propagam o contexto (o trace se parte ali), deslocamento de relógio por
 * máquina (clock skew) e o consumidor da fila como filho ou como link do publicador.
 */
final class TraceGenerator {

    /** Uma requisição: todos os spans que ela gerou (podem ser de mais de um traceId se a propagação quebrou). */
    record Request(String endpoint, Span root, List<Span> spans, long trueDurationUs, boolean slow, boolean error) {
        Set<String> traceIds() {
            Set<String> ids = new HashSet<>();
            for (Span s : spans) ids.add(s.traceId);
            return ids;
        }
    }

    static final long SLOW_THRESHOLD_US = 500_000;

    private final Random rng;
    final Set<String> nonPropagating = new HashSet<>();
    final Map<String, Long> hostOffsetUs = new HashMap<>();
    boolean asyncAsChild;
    boolean includeAsync = true;
    double paymentSlowRate = 0.02, paymentErrorRate = 0.01;
    /** Medianas (ms) de dois serviços que o cenário do caminho crítico acelera. */
    double inventoryMs = 8, paymentMs = 25;
    private List<Span> sink;
    private boolean anyError;

    TraceGenerator(long seed) {
        this.rng = new Random(seed);
    }

    // ---------- requisições ----------

    Request checkout() {
        return run("/checkout", start -> {
            Span gw = open(null, newTraceId(), "gateway", "POST /checkout", start);
            long t = start + us(0.8);
            Span orders = call(gw, "pedidos", "criarPedido", t);
            long o = orders.startUs + us(2.0 * jitter());
            long[] ends = new long[3];
            Span inv = call(orders, "estoque", "reservar", o + net());
            ends[0] = leaf(inv, inventoryMs);
            Span pri = call(orders, "precos", "calcular", o + net());
            long pc = pri.startUs + us(1.5 * jitter());
            Span cache = call(pri, "cache", "GET preco:sku", pc + net());
            long ce = leaf(cache, 0.6);
            ends[1] = finish(pri, ce + net() + us(1.2 * jitter()));
            Span pay = call(orders, "pagamento", "cobrar", o + net());
            double payMs = lognormal(paymentMs);
            if (rng.nextDouble() < paymentSlowRate) payMs += 400 + rng.nextDouble() * 500;
            if (rng.nextDouble() < paymentErrorRate) {
                pay.error = true;
                anyError = true;
            }
            ends[2] = finish(pay, pay.startUs + us(payMs));
            long afterParallel = Math.max(ends[0], Math.max(ends[1], ends[2])) + net();
            Span ship = call(orders, "frete", "cotar", afterParallel);
            long se = leaf(ship, 10);
            long oe = se + net() + us(1.0 * jitter());
            Span pub = null;
            if (includeAsync) {
                pub = call(orders, "pedidos", "publicar pedido.criado", oe);
                oe = finish(pub, oe + us(0.7));
            }
            finish(orders, oe);
            if (orders.error || pay.error) orders.error = true;
            long ge = finish(gw, oe + net() + us(0.5));
            gw.error = pay.error;
            if (pub != null) {
                long consume = pub.endUs + (long) (-Math.log(1 - rng.nextDouble()) * 2_000_000);
                Span cons = asyncAsChild
                        ? call(pub, "notificacoes", "consumir pedido.criado", consume)
                        : open(null, newTraceId(), "notificacoes", "consumir pedido.criado", consume);
                if (!asyncAsChild) cons.links.add(pub.traceId + ":" + pub.spanId);
                leaf(cons, 15);
            }
            return new long[]{ge};
        });
    }

    Request home() {
        return run("/home", start -> {
            Span gw = open(null, newTraceId(), "gateway", "GET /home", start);
            Span cat = call(gw, "catalogo", "vitrine", start + us(0.8));
            long c0 = cat.startUs + us(2.5 * jitter());
            Span cache = call(cat, "cache", "GET vitrine", c0 + net());
            long e1 = leaf(cache, 0.6);
            Span rec = call(cat, "recomendacoes", "paraVoce", c0 + net());
            long e2 = leaf(rec, 12);
            long ce = finish(cat, Math.max(e1, e2) + net());
            return new long[]{finish(gw, ce + net())};
        });
    }

    Request adminReport() {
        return run("/admin/relatorio", start -> {
            Span gw = open(null, newTraceId(), "gateway", "GET /admin/relatorio", start);
            Span rep = call(gw, "relatorios", "mensal", start + us(0.8));
            Span db = call(rep, "banco", "SELECT agregado", rep.startUs + us(1.0) + net());
            long de = leaf(db, 150);
            long re = finish(rep, de + net() + us(3 * jitter()));
            return new long[]{finish(gw, re + net())};
        });
    }

    /** Mistura de tráfego: 90% /home, 9,9% /checkout, 0,1% /admin/relatorio. */
    Request next() {
        double x = rng.nextDouble();
        return x < 0.90 ? home() : x < 0.999 ? checkout() : adminReport();
    }

    // ---------- mecânica ----------

    private interface Body {
        long[] build(long startUs);
    }

    private long clock;

    private Request run(String endpoint, Body body) {
        sink = new ArrayList<>();
        anyError = false;
        clock += 100_000;                       // as requisições não se sobrepõem no relógio "real"
        long start = clock;
        long end = body.build(start)[0];
        Span root = sink.get(0);
        List<Span> spans = sink;
        // aplica o relógio de cada máquina por último: os tempos acima eram os "verdadeiros"
        for (Span s : spans) {
            long off = hostOffsetUs.getOrDefault(s.host, 0L);
            s.startUs += off;
            s.endUs += off;
        }
        for (Span s : spans) if (s.parentId != null) for (Span p : spans) if (p.spanId.equals(s.parentId)) p.children.add(s);
        long dur = end - start;
        return new Request(endpoint, root, spans, dur, dur > SLOW_THRESHOLD_US, anyError);
    }

    private Span open(Span parent, String traceId, String service, String op, long startUs) {
        Span s = new Span(traceId, newSpanId(), parent == null ? null : parent.spanId, service, op, service + "-1");
        s.startUs = startUs;
        s.attributes.put("service.name", service);
        s.attributes.put("span.kind", parent == null ? "server" : "internal");
        sink.add(s);
        return s;
    }

    /** O chamador cria o span do chamado. Se o chamador não propaga o contexto, o chamado abre um trace novo. */
    private Span call(Span caller, String service, String op, long startUs) {
        boolean propagates = !nonPropagating.contains(caller.service);
        Span s = propagates ? open(caller, caller.traceId, service, op, startUs) : open(null, newTraceId(), service, op, startUs);
        s.attributes.put("rpc.method", op);
        return s;
    }

    private long leaf(Span s, double medianMs) {
        return finish(s, s.startUs + us(lognormal(medianMs)));
    }

    private static long finish(Span s, long endUs) {
        s.endUs = endUs;
        return endUs;
    }

    private long net() {
        return us(0.3 + rng.nextDouble() * 0.7);
    }

    private double jitter() {
        return 0.7 + rng.nextDouble() * 0.6;
    }

    private double lognormal(double medianMs) {
        return medianMs * Math.exp(0.35 * rng.nextGaussian());
    }

    private static long us(double ms) {
        return Math.round(ms * 1000);
    }

    private String newTraceId() {
        return String.format("%016x%016x", rng.nextLong(), rng.nextLong());
    }

    private String newSpanId() {
        return String.format("%016x", rng.nextLong());
    }
}
