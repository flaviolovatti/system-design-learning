package systemdesign.traffic.apigateway;

import java.util.PriorityQueue;

/**
 * Um gateway compartilhado por várias rotas, com um número fixo de requisições em voo (workers, conexões de saída).
 *
 * Premissas: chegadas em intervalos regulares, relógio simulado em ms; 400 vagas no gateway;
 * /produtos 2.000 req/s de 20 ms, /pedidos 500 req/s de 50 ms, /relatorios 50 req/s de 200 ms.
 * Aos 10 s o serviço de relatórios degrada para 10 s por resposta. Conta-se o intervalo de 10 s a 60 s.
 * Dentro do mesmo ms: liberações, depois chegadas de /relatorios, /pedidos e /produtos. Sem vaga = 503 na hora. Estourou o timeout da rota = 504 e a vaga é liberada.
 */
public final class SharedGateway {

    public static final String[] ROUTES = {"/produtos", "/pedidos", "/relatorios"};
    static final int[] EVERY_MS = {0, 2, 20};       // /produtos: 2 por ms (tratado à parte)
    static final int[] LAT_MS = {20, 50, 200};
    static final int DEGRADED_MS = 10_000, DEGRADE_AT = 10_000, END = 60_000;

    public record Config(String name, int slots, int reportsTimeoutMs, int reportsLimit) { }

    public record Result(int[] ok, int[] rejected, int[] timedOut, int[] total, int peakInFlight) {
        public double okPct(int r) { return 100.0 * ok[r] / total[r]; }
    }

    public static Result run(Config c) {
        // cada item: {liberaEm, rota}
        PriorityQueue<int[]> inFlight = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        int[] perRoute = new int[3];
        int[] ok = new int[3], rej = new int[3], to = new int[3], total = new int[3];
        int peak = 0;
        for (int t = 0; t < END; t++) {
            while (!inFlight.isEmpty() && inFlight.peek()[0] <= t) perRoute[inFlight.poll()[1]]--;
            // a rota rara é atendida primeiro no mesmo ms: sem isso, /produtos (2 por ms) sempre retomaria as vagas que ela mesma libera
            for (int r = 2; r >= 0; r--) {
                int arrivals = r == 0 ? 2 : (t % EVERY_MS[r] == 0 ? 1 : 0);
                for (int k = 0; k < arrivals; k++) {
                    boolean counted = t >= DEGRADE_AT;
                    if (counted) total[r]++;
                    if (inFlight.size() >= c.slots || (r == 2 && perRoute[2] >= c.reportsLimit)) {
                        if (counted) rej[r]++;
                        continue;
                    }
                    int lat = (r == 2 && t >= DEGRADE_AT) ? DEGRADED_MS : LAT_MS[r];
                    int hold = lat;
                    boolean timeout = false;
                    if (r == 2 && lat > c.reportsTimeoutMs) { hold = c.reportsTimeoutMs; timeout = true; }
                    inFlight.add(new int[]{t + hold, r});
                    perRoute[r]++;
                    if (counted) { if (timeout) to[r]++; else ok[r]++; }
                }
            }
            peak = Math.max(peak, inFlight.size());
        }
        return new Result(ok, rej, to, total, peak);
    }
}
