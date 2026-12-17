package systemdesign.traffic.apigateway;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Cadeia de filtros (plugins) do gateway com custo de CPU declarado por filtro.
 *
 * Cada requisição é de um tipo: válida, token inválido, preflight CORS (OPTIONS sem token) ou acima do limite.
 * Um filtro pode encerrar a requisição (curto-circuito); os filtros seguintes não rodam, exceto os marcados
 * como fase de resposta (o access log roda sempre, na volta).
 */
public final class FilterChain {

    public enum Kind { VALID, BAD_TOKEN, PREFLIGHT, OVER_LIMIT }

    /** stops: o filtro encerra a requisição com esta resposta para este tipo (null = deixa passar). */
    public record Filter(String name, int costUs, boolean responsePhase, Map<Kind, String> stops) { }

    public static final Filter LOG = new Filter("access log", 30, true, Map.of());
    public static final Filter REQ_ID = new Filter("request id", 5, false, Map.of());
    public static final Filter CORS = new Filter("CORS", 10, false, Map.of(Kind.PREFLIGHT, "204 preflight"));
    /** Valida assinatura e exp do JWT localmente (ver exemplo 67). Preflight não tem token: 401. */
    public static final Filter AUTH = new Filter("authn (JWT local)", 150, false,
            Map.of(Kind.BAD_TOKEN, "401", Kind.PREFLIGHT, "401 (preflight quebrado)"));
    public static final Filter RATE = new Filter("rate limit", 20, false, Map.of(Kind.OVER_LIMIT, "429"));
    public static final Filter TRANSFORM = new Filter("validação + transformação do corpo", 400, false, Map.of());

    public record Result(long totalUs, Map<String, Integer> outcomes, Map<Kind, Integer> costPerKind, int validCostUs) {
        public double avgUs(int n) { return totalUs / (double) n; }
    }

    /** Sorteia tipos com semente fixa: 72% válidas, 20% token inválido, 3% preflight, 5% acima do limite. */
    public static Kind[] traffic(int n, long seed) {
        SplittableRandom rnd = new SplittableRandom(seed);
        Kind[] k = new Kind[n];
        for (int i = 0; i < n; i++) {
            double u = rnd.nextDouble();
            k[i] = u < 0.72 ? Kind.VALID : u < 0.92 ? Kind.BAD_TOKEN : u < 0.95 ? Kind.PREFLIGHT : Kind.OVER_LIMIT;
        }
        return k;
    }

    public static Result run(List<Filter> chain, Kind[] reqs) {
        Map<Kind, Integer> costPerKind = new HashMap<>();
        for (Kind k : Kind.values()) costPerKind.put(k, cost(chain, k));
        Map<String, Integer> outcomes = new java.util.TreeMap<>();
        long total = 0;
        for (Kind k : reqs) {
            total += costPerKind.get(k);
            outcomes.merge(outcome(chain, k), 1, Integer::sum);
        }
        return new Result(total, outcomes, costPerKind, costPerKind.get(Kind.VALID));
    }

    static int cost(List<Filter> chain, Kind k) {
        int us = 0; boolean stopped = false;
        for (Filter f : chain) {
            if (stopped && !f.responsePhase) continue;
            us += f.costUs;
            if (!stopped && f.stops.containsKey(k)) stopped = true;
        }
        return us;
    }

    static String outcome(List<Filter> chain, Kind k) {
        for (Filter f : chain) if (f.stops.containsKey(k)) return f.stops.get(k);
        return "repassada ao upstream";
    }

    /**
     * Autenticação delegada por introspecção remota no provedor de identidade, com ou sem cache por token.
     * Premissas: 5.000 usuários, 100.000 requisições em 10 min (escolha uniforme com semente fixa), cada usuário com um token.
     * Devolve o número de chamadas ao provedor.
     */
    public static int introspectionCalls(int requests, int users, double durationS, double cacheTtlS, long seed) {
        SplittableRandom rnd = new SplittableRandom(seed);
        Map<Integer, Double> cachedAt = new HashMap<>();
        int calls = 0;
        for (int i = 0; i < requests; i++) {
            double t = durationS * i / requests;
            int u = rnd.nextInt(users);
            Double at = cachedAt.get(u);
            if (cacheTtlS > 0 && at != null && t - at < cacheTtlS) continue;
            calls++;
            cachedAt.put(u, t);
        }
        return calls;
    }
}
