package systemdesign.traffic.connectionpool;

import java.util.Random;

/**
 * Conexões longas (HTTP/2, gRPC) atrás de um balanceador L4: o balanceador só escolhe o backend quando a
 * conexão abre. Quatro backends; um quinto entra em t = 60 s (scale-up). Cada um dos 100 clientes tem uma
 * conexão e manda tudo por ela.
 *
 * Com {@code maxAgeMs} (o MAX_CONNECTION_AGE do gRPC), o servidor fecha a conexão depois dessa idade, com
 * uma variação aleatória, e o cliente reconecta, passando de novo pelo balanceador.
 */
final class StickyConnections {

    /** Fração das requisições que vão ao backend novo, por janela de 60 s depois que ele entra. */
    static double[] newBackendShare(double maxAgeMs, long seed) {
        Random rnd = new Random(seed);
        int clients = 100, windows = 5;
        double addAt = 60_000, end = addAt + windows * 60_000.0;
        int[] backendOf = new int[clients];
        double[] expires = new double[clients];
        int rr = 0;
        for (int c = 0; c < clients; c++) {
            backendOf[c] = rr++ % 4;
            expires[c] = maxAgeMs <= 0 ? Double.POSITIVE_INFINITY : rnd.nextDouble() * maxAgeMs;   // idades espalhadas
        }
        long[] total = new long[windows], toNew = new long[windows];
        for (double t = 0; t < end; t += 100) {                 // cada cliente manda 1 requisição a cada 100 ms
            int nBackends = t >= addAt ? 5 : 4;
            for (int c = 0; c < clients; c++) {
                if (t >= expires[c]) {
                    backendOf[c] = rr++ % nBackends;             // reconecta: o balanceador escolhe de novo
                    expires[c] = t + maxAgeMs * (0.9 + 0.2 * rnd.nextDouble());
                }
                if (t >= addAt) {
                    int w = (int) ((t - addAt) / 60_000);
                    total[w]++;
                    if (backendOf[c] == 4) toNew[w]++;
                }
            }
        }
        double[] share = new double[windows];
        for (int w = 0; w < windows; w++) share[w] = (double) toNew[w] / total[w];
        return share;
    }
}
