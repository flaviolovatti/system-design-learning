package systemdesign.traffic.apigateway;

/**
 * Tela inicial de um app: quem monta a resposta e quantos bytes atravessam a rede do cliente.
 *
 * Premissas: a tela precisa de perfil, pedidos recentes, recomendações, carrinho e notificações (onda 1, em paralelo)
 * e dos detalhes dos 3 pedidos mais recentes (onda 2, depende da onda 1). Cada serviço responde em 20 ms.
 * Dentro do datacenter o RTT é 1 ms. Tempo = ondas pela rede do cliente × RTT + tempo dos serviços + bytes ÷ banda.
 */
public final class BffModel {

    public record Network(String name, double rttMs, double kBytesPerMs) { }

    /** 4G razoável: RTT 120 ms, 2 Mbit/s (250 KB/s). Fibra: RTT 30 ms, 25 Mbit/s. */
    public static final Network MOBILE = new Network("celular 4G", 120, 0.25);
    public static final Network WEB = new Network("navegador em fibra", 30, 3.125);

    // KB que cada serviço devolve (formato completo) e o que a tela do celular realmente usa
    static final double[] FULL_KB = {6, 40, 30, 8, 12};
    static final double[] MOBILE_KB = {1.5, 4, 6, 2, 2};
    static final double DETAIL_FULL_KB = 10, DETAIL_MOBILE_KB = 2;
    static final int DETAILS = 3;
    static final double SERVICE_MS = 20, DC_RTT_MS = 1;
    /** GraphQL: a query sobe no corpo (KB) e o planner da federação custa alguns ms. */
    static final double GQL_QUERY_KB = 1.5, GQL_PLAN_MS = 2;

    public enum Option { DIRECT, GENERIC_AGGREGATE, BFF, GRAPHQL }

    public record Cost(int clientRoundTrips, int clientRequests, double kb, double ms) { }

    static double sum(double[] a) { double s = 0; for (double v : a) s += v; return s; }

    public static Cost cost(Option o, Network n, boolean trimmedForMobile) {
        double full = sum(FULL_KB) + DETAILS * DETAIL_FULL_KB;
        double trimmed = sum(MOBILE_KB) + DETAILS * DETAIL_MOBILE_KB;
        return switch (o) {
            // cliente chama cada serviço pelo gateway (passthrough): 2 ondas pela rede do cliente
            case DIRECT -> new Cost(2, 5 + DETAILS, full, 2 * n.rttMs() + 2 * SERVICE_MS + full / n.kBytesPerMs());
            // um endpoint /home igual para todos os clientes: 1 ida e volta, mas devolve o formato completo
            case GENERIC_AGGREGATE -> new Cost(1, 1, full, n.rttMs() + 2 * (DC_RTT_MS + SERVICE_MS) + full / n.kBytesPerMs());
            // BFF do cliente: 1 ida e volta e só os campos que a tela usa
            case BFF -> {
                double kb = trimmedForMobile ? trimmed : full;
                yield new Cost(1, 1, kb, n.rttMs() + 2 * (DC_RTT_MS + SERVICE_MS) + kb / n.kBytesPerMs());
            }
            // GraphQL federado: o cliente pede os campos; o roteador planeja e chama os subgrafos em 2 ondas
            case GRAPHQL -> {
                double kb = (trimmedForMobile ? trimmed : full) + GQL_QUERY_KB;
                yield new Cost(1, 1, kb, n.rttMs() + GQL_PLAN_MS + 2 * (DC_RTT_MS + SERVICE_MS) + kb / n.kBytesPerMs());
            }
        };
    }
}
