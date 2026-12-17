package systemdesign.traffic.apigateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tabela de rotas de um gateway: casa host, prefixo de path e cabeçalhos e escolhe um upstream.
 *
 * Dois modos de escolha:
 * <ul>
 *   <li>{@link #firstMatch}: a primeira rota declarada que casa (como uma lista de if/else);</li>
 *   <li>{@link #mostSpecific}: entre as que casam, vence host exato, depois o prefixo mais longo,
 *       depois mais cabeçalhos exigidos (a ordem de precedência da Gateway API do Kubernetes).</li>
 * </ul>
 * Rotas com {@code canaryPercent} mandam essa fração dos usuários para {@code canaryUpstream},
 * decidindo por hash do id do usuário: o mesmo usuário cai sempre no mesmo lado.
 */
public final class Router {

    public record Route(String name, String host, String prefix, Map<String, String> headers,
                        String upstream, String stripPrefix, String canaryUpstream, int canaryPercent) {
        static Route of(String name, String host, String prefix, String upstream) {
            return new Route(name, host, prefix, Map.of(), upstream, null, null, 0);
        }

        boolean matches(Request r) {
            if (!host.equals("*") && !host.equals(r.host())) return false;
            if (!r.path().startsWith(prefix)) return false;
            // prefixo casa por segmento: /pedidos casa /pedidos/7, mas não /pedidosx
            if (r.path().length() > prefix.length() && !prefix.endsWith("/") && r.path().charAt(prefix.length()) != '/') return false;
            for (var h : headers.entrySet()) if (!h.getValue().equals(r.headers().get(h.getKey()))) return false;
            return true;
        }
    }

    public record Request(String host, String path, Map<String, String> headers, String userId) { }

    public record Decision(Route route, String upstream, String upstreamPath) { }

    private final List<Route> routes = new ArrayList<>();

    public Router add(Route r) { routes.add(r); return this; }

    public List<Route> routes() { return routes; }

    public Decision firstMatch(Request r) {
        for (Route rt : routes) if (rt.matches(r)) return decide(rt, r);
        return null;
    }

    public Decision mostSpecific(Request r) {
        Route best = null;
        for (Route rt : routes) {
            if (!rt.matches(r)) continue;
            if (best == null || compare(rt, best) > 0) best = rt;
        }
        return best == null ? null : decide(best, r);
    }

    /** > 0 se a for mais específica que b. Empate: a declarada antes vence (a não substitui b). */
    static int compare(Route a, Route b) {
        int ha = a.host.equals("*") ? 0 : 1, hb = b.host.equals("*") ? 0 : 1;
        if (ha != hb) return ha - hb;
        if (a.prefix.length() != b.prefix.length()) return a.prefix.length() - b.prefix.length();
        return a.headers.size() - b.headers.size();
    }

    private static Decision decide(Route rt, Request r) {
        String up = rt.upstream;
        if (rt.canaryUpstream != null && bucket(r.userId()) < rt.canaryPercent) up = rt.canaryUpstream;
        String path = rt.stripPrefix != null ? r.path().substring(rt.stripPrefix.length()) : r.path();
        if (path.isEmpty()) path = "/";
        return new Decision(rt, up, path);
    }

    /** Balde 0..99 por FNV-1a de 32 bits do id do usuário (estável entre execuções e réplicas do gateway). */
    public static int bucket(String userId) {
        int h = 0x811C9DC5;
        for (int i = 0; i < userId.length(); i++) { h ^= userId.charAt(i); h *= 0x01000193; }
        return Integer.remainderUnsigned(h, 100);
    }
}
