package systemdesign.traffic.taillatency;

import java.util.ArrayList;
import java.util.List;

/**
 * Coordinated omission: o gerador de carga que espera cada resposta antes de mandar a próxima
 * "combina" com o servidor lento e para de medir justamente quando ele trava.
 *
 * Servidor: 0,5 ms por requisição, uma requisição planejada a cada 1 ms (50% ocupado), uma pausa de 1 s no meio de 10 s.
 *  - Laço fechado (manda, espera, manda): durante a pausa só uma requisição está em voo; ela registra
 *    ~1 s e as outras 999 que deveriam ter sido enviadas simplesmente não existem na amostra.
 *  - Taxa fixa (uma requisição a cada 1 ms, medindo desde o horário em que DEVERIA ter saído): as
 *    requisições da pausa entram na fila e registram de ~1000 ms a ~0 ms. É o que um usuário veria.
 */
final class CoordinatedOmission {

    record Run(double[] latencies, int samples) {
    }

    private CoordinatedOmission() {
    }

    static final double TEST_MS = 10_000, PAUSE_AT = 5_000, PAUSE_MS = 1_000, SERVICE_MS = 0.5, INTERVAL_MS = 1.0;

    /** Quanto tempo o servidor leva para terminar algo que começa em {@code start}. */
    private static double finish(double start) {
        double end = start + SERVICE_MS;
        if (start < PAUSE_AT + PAUSE_MS && end > PAUSE_AT) end += PAUSE_MS - Math.max(0, start - PAUSE_AT);
        return end;
    }

    static Run closedLoop() {
        List<Double> lat = new ArrayList<>();
        double t = 0;
        while (t < TEST_MS) {
            double end = finish(t);
            lat.add(end - t);
            t = Math.max(end, t + INTERVAL_MS);         // espera a resposta antes de mandar a próxima
        }
        return new Run(sorted(lat), lat.size());
    }

    static Run openLoop() {
        List<Double> lat = new ArrayList<>();
        double serverFree = 0;
        for (double intended = 0; intended < TEST_MS; intended += INTERVAL_MS) {
            double start = Math.max(intended, serverFree);
            double end = finish(start);
            serverFree = end;
            lat.add(end - intended);                    // medido desde o horário planejado
        }
        return new Run(sorted(lat), lat.size());
    }

    private static double[] sorted(List<Double> l) {
        return l.stream().mapToDouble(Double::doubleValue).sorted().toArray();
    }
}
