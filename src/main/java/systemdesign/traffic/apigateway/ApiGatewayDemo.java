package systemdesign.traffic.apigateway;

import static systemdesign.common.Console.title;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import systemdesign.traffic.apigateway.FilterChain.Filter;
import systemdesign.traffic.apigateway.FilterChain.Kind;
import systemdesign.traffic.apigateway.Router.Request;
import systemdesign.traffic.apigateway.Router.Route;

/**
 * Demo de API gateway e BFF em 7 cenários.
 * Acompanhe a saída junto com docs/traffic/93-api-gateway.html.
 *
 * Tudo roda em tempo simulado, com sementes fixas e premissas declaradas em cada classe: a saída é a mesma em toda execução.
 */
public class ApiGatewayDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_routing();
        scenario2_filterChain();
        scenario3_fanOut();
        scenario4_bff();
        scenario5_retries();
        scenario6_sharedGateway();
        scenario7_edgeInternalMesh();
    }

    // ------------------------------------------------------------------ 1
    static Router routes() {
        return new Router()
                .add(Route.of("pedidos", "api.loja.com", "/pedidos", "pedidos-v1"))
                .add(new Route("pedidos-v2", "api.loja.com", "/pedidos", Map.of("X-Api-Version", "2"), "pedidos-v2", null, null, 0))
                .add(Route.of("relatorios", "api.loja.com", "/pedidos/relatorios", "relatorios"))
                .add(new Route("catalogo-v2", "*", "/v2/produtos", Map.of(), "catalogo-v2", "/v2", null, 0))
                .add(Route.of("catalogo", "*", "/produtos", "catalogo-v1"))
                .add(Route.of("parceiros", "parceiros.loja.com", "/", "parceiros-api"))
                .add(new Route("carrinho", "*", "/carrinho", Map.of(), "carrinho", null, "carrinho-canary", 5));
    }

    static String show(Router.Decision d) {
        return d == null ? "404 (nenhuma rota)" : d.upstream() + " " + d.upstreamPath();
    }

    static void scenario1_routing() {
        title("Cenário 1 — Roteamento por host, path e cabeçalho: primeira que casa × mais específica");
        Router r = routes();
        System.out.println("  rotas, na ordem em que foram declaradas:");
        for (Route rt : r.routes()) {
            System.out.printf("    %-12s host=%-19s prefixo=%-20s %-22s → %s%s%n", rt.name(), rt.host(), rt.prefix(),
                    rt.headers().isEmpty() ? "" : rt.headers().toString().replaceAll("[{}]", ""), rt.upstream(),
                    (rt.stripPrefix() != null ? " (remove " + rt.stripPrefix() + ")" : "")
                            + (rt.canaryUpstream() != null ? " (" + rt.canaryPercent() + "% → " + rt.canaryUpstream() + ")" : ""));
        }
        List<Request> reqs = List.of(
                new Request("api.loja.com", "/pedidos/42", Map.of(), "u-1"),
                new Request("api.loja.com", "/pedidos/42", Map.of("X-Api-Version", "2"), "u-1"),
                new Request("api.loja.com", "/pedidos/relatorios/mensal", Map.of(), "u-1"),
                new Request("parceiros.loja.com", "/produtos/9", Map.of(), "u-1"),
                new Request("api.loja.com", "/v2/produtos/9", Map.of(), "u-1"),
                new Request("api.loja.com", "/produtosx", Map.of(), "u-1"));
        System.out.printf("%n  %-46s %-34s %-34s%n", "requisição", "primeira que casa", "mais específica");
        int wrong = 0;
        for (Request q : reqs) {
            String h = q.headers().isEmpty() ? "" : " " + q.headers().toString().replaceAll("[{}]", "");
            String a = show(r.firstMatch(q)), b = show(r.mostSpecific(q));
            if (!a.equals(b)) wrong++;
            System.out.printf("  %-46s %-34s %-34s%s%n", q.host() + q.path() + h, a, b, a.equals(b) ? "" : "  ≠");
        }
        System.out.printf("  » Em %d de %d requisições a ordem de declaração manda para o upstream errado: /pedidos, declarada primeiro, engole a versão 2,%n", wrong, reqs.size());
        System.out.println("    os relatórios e até o host de parceiros cai no catálogo. Precedência por host, depois prefixo, depois cabeçalhos resolve.");
        System.out.println("  » O prefixo casa por segmento: /produtosx não é /produtos.");

        int canary = 0, flips = 0;
        for (int i = 0; i < 10_000; i++) {
            Request q = new Request("api.loja.com", "/carrinho", Map.of(), "u-" + i);
            String a = r.mostSpecific(q).upstream(), b = r.mostSpecific(q).upstream();
            if (a.equals("carrinho-canary")) canary++;
            if (!a.equals(b)) flips++;
        }
        System.out.printf("%n  canário de /carrinho (5%% por hash FNV-1a do id do usuário), 10.000 usuários: %,d no canário (%.2f%%), %d trocaram de lado entre duas chamadas%n",
                canary, canary / 100.0, flips);
        System.out.println("  » Por hash do usuário (e não sorteio por requisição), cada pessoa vê sempre a mesma versão, em qualquer réplica do gateway.");
    }

    // ------------------------------------------------------------------ 2
    static void scenario2_filterChain() {
        title("Cenário 2 — Cadeia de filtros: a ordem decide o custo e o que quebra");
        System.out.println("  premissas de CPU por filtro: access log 30 µs, request id 5 µs, CORS 10 µs, authn (JWT local) 150 µs, rate limit 20 µs,");
        System.out.println("  validação + transformação do corpo 400 µs. Tráfego: 100.000 requisições, 72% válidas, 20% token inválido, 3% preflight CORS, 5% acima do limite.");
        Kind[] traffic = FilterChain.traffic(100_000, 93);
        int[] count = new int[4];
        for (Kind k : traffic) count[k.ordinal()]++;
        System.out.printf("  sorteio (semente 93): %,d válidas, %,d token inválido, %,d preflight, %,d acima do limite%n",
                count[0], count[1], count[2], count[3]);
        Map<String, List<Filter>> orders = new java.util.LinkedHashMap<>();
        orders.put("A: log, id, corpo, authn, limite, CORS", List.of(FilterChain.LOG, FilterChain.REQ_ID, FilterChain.TRANSFORM, FilterChain.AUTH, FilterChain.RATE, FilterChain.CORS));
        orders.put("B: id, CORS, authn, limite, corpo, log", List.of(FilterChain.REQ_ID, FilterChain.CORS, FilterChain.AUTH, FilterChain.RATE, FilterChain.TRANSFORM, FilterChain.LOG));
        System.out.printf("%n  %-40s %12s %12s %12s %16s%n", "ordem", "CPU total", "µs/req", "válida (µs)", "rejeitada (µs)");
        FilterChain.Result[] res = new FilterChain.Result[2];
        int i = 0;
        for (var e : orders.entrySet()) {
            FilterChain.Result x = FilterChain.run(e.getValue(), traffic);
            res[i++] = x;
            System.out.printf("  %-40s %9.2f s %12.1f %12d %16d%n", e.getKey(), x.totalUs() / 1e6, x.avgUs(traffic.length),
                    x.validCostUs(), x.costPerKind().get(Kind.BAD_TOKEN));
        }
        System.out.println();
        int j = 0;
        for (var e : orders.entrySet()) {
            System.out.printf("  respostas na ordem %s: %s%n", e.getKey().substring(0, 1), res[j++].outcomes().toString().replaceAll("[{}]", ""));
        }
        System.out.printf("  » A ordem A gasta %.0f%% a mais de CPU: transforma o corpo de quem nem tem token válido.%n",
                100.0 * (res[0].totalUs() - res[1].totalUs()) / res[1].totalUs());
        System.out.println("  » E quebra o CORS: o preflight (OPTIONS, sem token) chega ao authn antes do filtro de CORS e leva 401; o navegador bloqueia a chamada real.");
        System.out.println("  » A requisição válida custa o mesmo nas duas (615 µs): a diferença está no que é rejeitado cedo.");

        System.out.println();
        System.out.println("  authn delegada ao provedor de identidade por introspecção remota (premissa: +2 ms por chamada ao provedor)");
        System.out.println("  5.000 usuários, 100.000 requisições em 10 min, um token por usuário:");
        System.out.printf("  %-36s %22s %22s%n", "", "chamadas ao provedor", "latência extra média");
        for (double ttl : new double[]{0, 30, 60, 300}) {
            int calls = FilterChain.introspectionCalls(100_000, 5_000, 600, ttl, 93);
            System.out.printf("  %-36s %22s %19.3f ms%n", ttl == 0 ? "introspecção a cada requisição" : String.format("cache por token de %.0f s", ttl),
                    String.format("%,d", calls), 2.0 * calls / 100_000);
        }
        System.out.println("  » Validar JWT localmente (150 µs, exemplo 67) não chama ninguém. Com introspecção, o cache corta as chamadas,");
        System.out.println("    mas um token revogado continua aceito até o cache expirar: o TTL do cache é a janela de revogação.");
    }

    // ------------------------------------------------------------------ 3
    static void scenario3_fanOut() {
        title("Cenário 3 — Agregação no gateway: sequencial × paralelo × orçamento de latência");
        System.out.println("  página de produto = catálogo → estoque (depende do SKU), preço, avaliações e recomendações (opcionais); +2 ms do gateway");
        System.out.println("  premissas: medianas 18, 12, 10, 35, 55 ms; caudas lentas de 1%, 1%, 0,5%, 3% e 5% (× 8, 8, 8, 10, 12); 20.000 páginas, semente 93");
        System.out.printf("%n  %-38s %9s %9s %10s %10s %10s %9s%n", "estratégia", "p50", "p99", "p99,9", "completa", "parcial", "erro");
        print("sequencial", FanOut.run(FanOut.Strategy.SEQUENTIAL, 0, 20_000, 93));
        print("paralelo, espera todos", FanOut.run(FanOut.Strategy.PARALLEL_ALL, 0, 20_000, 93));
        for (double b : new double[]{80, 120, 200, 400}) {
            print(String.format("paralelo, orçamento de %.0f ms", b), FanOut.run(FanOut.Strategy.BUDGET, b, 20_000, 93));
        }
        System.out.println("  » Paralelo derruba o p50, mas esperar todos herda a cauda do mais lento: as recomendações (5% × 12) mandam no p99.");
        System.out.println("  » Com orçamento, o opcional atrasado é cortado e a página sai parcial (sem recomendações) em vez de lenta.");
        System.out.println("  » Orçamento curto demais começa a derrubar o essencial: aí a página inteira vira erro.");
    }

    static void print(String name, FanOut.Result r) {
        System.out.printf("  %-38s %6.1f ms %6.1f ms %7.1f ms %9.2f%% %9.2f%% %8.2f%%%n", name, r.p(.5), r.p(.99), r.p(.999),
                r.pct(r.complete()), r.pct(r.degraded()), r.pct(r.failed()));
    }

    // ------------------------------------------------------------------ 4
    static void scenario4_bff() {
        title("Cenário 4 — Tela inicial do app: cliente chama tudo × endpoint genérico × BFF × GraphQL federado");
        System.out.println("  premissas: onda 1 = perfil, pedidos, recomendações, carrinho, notificações; onda 2 = detalhes dos 3 pedidos;");
        System.out.println("  20 ms por serviço, RTT de 1 ms dentro do datacenter. Formato completo 126 KB; o que a tela do celular usa, 21,5 KB.");
        for (BffModel.Network n : new BffModel.Network[]{BffModel.MOBILE, BffModel.WEB}) {
            System.out.printf("%n  %s (RTT %.0f ms, %.0f KB/s)%n", n.name(), n.rttMs(), n.kBytesPerMs() * 1000);
            System.out.printf("  %-44s %12s %12s %10s %10s%n", "opção", "idas/voltas", "requisições", "KB", "tempo");
            boolean mobile = n == BffModel.MOBILE;
            row("cliente chama cada serviço (passthrough)", BffModel.cost(BffModel.Option.DIRECT, n, mobile));
            row("endpoint /home genérico (formato completo)", BffModel.cost(BffModel.Option.GENERIC_AGGREGATE, n, mobile));
            row(mobile ? "BFF do celular (só os campos da tela)" : "BFF web (a tela usa o formato completo)", BffModel.cost(BffModel.Option.BFF, n, mobile));
            row("GraphQL federado (query pede os campos)", BffModel.cost(BffModel.Option.GRAPHQL, n, mobile));
        }
        System.out.println("  » No celular, o que pesa é RTT e banda: tirar uma ida e volta economiza 120 ms e cortar o payload, mais ~420 ms.");
        System.out.println("  » Na fibra, as opções ficam a poucos ms umas das outras: o BFF web ganha pouco sobre um endpoint agregado.");
        System.out.println("  » GraphQL chega perto do BFF em bytes sem um backend por cliente, em troca de planner, cache HTTP mais difícil e controle de custo da query.");
    }

    static void row(String name, BffModel.Cost c) {
        System.out.printf("  %-44s %12d %12d %10.1f %7.0f ms%n", name, c.clientRoundTrips(), c.clientRequests(), c.kb(), c.ms());
    }

    // ------------------------------------------------------------------ 5
    static void scenario5_retries() {
        title("Cenário 5 — Retry no gateway: só o que é idempotente (ou com chave de idempotência)");
        System.out.println("  premissas por tentativa: 2% conexão recusada (nada executou), 3% executou mas a resposta se perdeu; no máximo 1 retry; 10.000 requisições");
        System.out.printf("%n  %-58s %10s %10s %12s %16s%n", "política", "GET ok", "POST ok", "tentativas", "cobranças duplas");
        for (RetryPolicy.Policy p : RetryPolicy.Policy.values()) {
            RetryPolicy.Result g = RetryPolicy.run(p, false, 10_000, 93), po = RetryPolicy.run(p, true, 10_000, 94);
            System.out.printf("  %-58s %9.2f%% %9.2f%% %12s %16d%n", p.label(), g.ok() / 100.0, po.ok() / 100.0,
                    String.format("%,d", g.attempts() + po.attempts()), po.duplicates());
        }
        System.out.println("  » Repetir um POST cuja resposta se perdeu cobra duas vezes: o serviço já tinha executado.");
        System.out.println("  » Conexão recusada é segura de repetir para qualquer método: a requisição nem chegou.");
        System.out.println("  » Com Idempotency-Key (exemplo 14), o serviço reconhece a repetição e devolve o resultado guardado: retry em tudo sem duplicar.");
    }

    // ------------------------------------------------------------------ 6
    static void scenario6_sharedGateway() {
        title("Cenário 6 — Gateway compartilhado: uma rota lenta derruba as outras");
        System.out.println("  premissas: 400 requisições em voo no gateway; /produtos 2.000 req/s × 20 ms, /pedidos 500 req/s × 50 ms, /relatorios 50 req/s × 200 ms");
        System.out.println("  aos 10 s o serviço de relatórios passa a responder em 10 s; contagem de 10 s a 60 s. Em voo normal (Lei de Little): 40 + 25 + 10 = 75.");
        SharedGateway.Config[] cfgs = {
                new SharedGateway.Config("timeout 30 s, sem limite por rota", 400, 30_000, Integer.MAX_VALUE),
                new SharedGateway.Config("timeout de 1 s em /relatorios", 400, 1_000, Integer.MAX_VALUE),
                new SharedGateway.Config("timeout 30 s + no máximo 40 em voo em /relatorios", 400, 30_000, 40),
        };
        System.out.printf("%n  %-50s %12s %12s %14s %10s%n", "configuração", "/produtos ok", "/pedidos ok", "/relatorios ok", "pico");
        for (SharedGateway.Config c : cfgs) {
            SharedGateway.Result r = SharedGateway.run(c);
            System.out.printf("  %-50s %11.2f%% %11.2f%% %13.2f%% %10d%n", c.name(), r.okPct(0), r.okPct(1), r.okPct(2), r.peakInFlight());
        }
        System.out.println("  » 50 req/s × 10 s = 500 em voo só de relatórios: passa das 400 vagas e /produtos, que não tem nada a ver, recebe 503.");
        System.out.println("  » Timeout curto ou limite por rota (um bulkhead, exemplo 07) prende o estrago na rota doente.");
        System.out.println("  » O mesmo vale para lógica de negócio no gateway: um plugin com bug ou um deploy ruim de um time atinge todas as rotas.");
    }

    // ------------------------------------------------------------------ 7
    static void scenario7_edgeInternalMesh() {
        title("Cenário 7 — Tráfego interno: gateway central (hairpin) × sidecar (service mesh) × biblioteca no cliente");
        System.out.println("  chamada externa: gateway → A; A chama B e C em paralelo; C chama D. 3 chamadas internas, 2 no caminho crítico (A→C→D).");
        System.out.println("  premissas: RTT interno 0,5 ms; gateway processa em 1 ms; cada sidecar 0,25 ms por passagem; 200 pods; 5.000 req/s externas;");
        System.out.println("  gateway atende 2.500 req/s por vCPU; sidecar = 0,05 vCPU + 60 MB por pod.");
        double rtt = 0.5, gw = 1.0, side = 0.25;
        int internal = 3, critical = 2, pods = 200, ext = 5_000;
        double perGw = 2_500;
        // extra no caminho crítico por chamada interna
        double hairpin = critical * (rtt + gw);
        double mesh = critical * 2 * side + side;  // + o sidecar de entrada de A
        int gwRpsHair = ext * (1 + internal), gwRps = ext;
        System.out.printf("%n  %-36s %16s %20s %20s %22s%n", "opção", "extra no crítico", "req/s no gateway", "vCPU de proxy", "memória de proxy");
        System.out.printf("  %-36s %13.2f ms %20s %20.1f %22s%n", "biblioteca no cliente (LB + retry)", 0.0, String.format("%,d", gwRps), gwRps / perGw, "—");
        System.out.printf("  %-36s %13.2f ms %20s %20.1f %22s%n", "gateway central também no interno", hairpin, String.format("%,d", gwRpsHair), gwRpsHair / perGw, "—");
        System.out.printf("  %-36s %13.2f ms %20s %20.1f %19.1f GB%n", "sidecar em cada pod (mesh)", mesh, String.format("%,d", gwRps), gwRps / perGw + pods * 0.05, pods * 60 / 1000.0);
        System.out.println("  » O hairpin multiplica por 4 o tráfego do gateway e o torna ponto único de falha também do tráfego interno.");
        System.out.println("  » O mesh tira o gateway do caminho interno (mTLS, retry, métricas por chamada) ao custo de um proxy por pod.");
        System.out.println("  » A biblioteca é a mais barata, mas precisa existir e ser atualizada em cada linguagem.");
        System.out.println("  » Divisão usual: borda (WAF, TLS, DDoS) → gateway de API (rotas públicas, authn, limites) → mesh para leste-oeste.");
    }
}
