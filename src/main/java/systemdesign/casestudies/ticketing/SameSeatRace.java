package systemdesign.casestudies.ticketing;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Muitos compradores clicam no MESMO assento ao mesmo tempo. Quatro jeitos de gravar a venda.
 *
 * Modelo de tempo: cada ida ao banco leva 1 ms (0,5 ms para ir, 0,5 ms para voltar) e a aplicação gasta 4 ms entre
 * ler o assento e gravar a venda (validar, montar a resposta, chamar outro serviço). Essa janela de 5 ms entre a
 * leitura e a escrita é onde mora o problema.
 *
 *  - LER_E_GRAVAR:   SELECT status; ... ; UPDATE status = 'SOLD'. Sem proteção: todos que leram FREE antes da
 *                    primeira escrita recebem "confirmado".
 *  - FOR_UPDATE:     SELECT ... FOR UPDATE trava a linha até o COMMIT. Seguro, mas serializa a fila inteira,
 *                    inclusive quem vai descobrir que o assento já foi vendido.
 *  - OTIMISTA:       lê status e versão; UPDATE ... WHERE version = v. Quem perdeu a corrida vê 0 linhas.
 *  - CONDICIONAL:    UPDATE ... SET status = 'SOLD' WHERE id = ? AND status = 'FREE'. Uma ida ao banco e o próprio
 *                    banco decide quem ganha.
 */
final class SameSeatRace {

    enum Strategy { LER_E_GRAVAR, FOR_UPDATE, OTIMISTA, CONDICIONAL }

    record Result(Strategy strategy, int confirmed, int finalOwner, int conflicts, int waitedForLock,
                  long roundTrips, double p50Ms, double p99Ms, double maxMs) {
    }

    static final double HALF_RTT = 0.5, APP_MS = 4;

    private SameSeatRace() {
    }

    static Result run(Strategy s, int buyers, double windowMs, long seed) {
        Random rnd = new Random(seed);
        EventLoop loop = new EventLoop();
        // estado da linha do assento no banco
        boolean[] sold = {false};
        int[] owner = {-1};
        int[] version = {1};
        int[] lockOwner = {-1};
        ArrayDeque<Runnable> lockWaiters = new ArrayDeque<>();
        int[] confirmed = {0}, conflicts = {0}, waited = {0};
        long[] trips = {0};
        List<Double> latencies = new ArrayList<>();

        for (int i = 0; i < buyers; i++) {
            int id = i;
            double arrive = rnd.nextDouble() * windowMs;
            switch (s) {
                case LER_E_GRAVAR -> loop.at(arrive + HALF_RTT, () -> {
                    trips[0]++;
                    boolean sawFree = !sold[0];                         // SELECT status
                    loop.after(HALF_RTT + APP_MS + HALF_RTT, () -> {    // volta, processa, manda o UPDATE
                        trips[0]++;
                        if (sawFree) {
                            sold[0] = true;
                            owner[0] = id;                              // UPDATE sem condição: o último a gravar fica com o dono
                            confirmed[0]++;
                        }
                        latencies.add(loop.now + HALF_RTT - arrive);
                    });
                });
                case FOR_UPDATE -> loop.at(arrive + HALF_RTT, () -> {
                    trips[0]++;
                    Runnable critical = () -> {
                        double acquired = loop.now;
                        boolean sawFree = !sold[0];
                        loop.after(HALF_RTT + APP_MS + HALF_RTT, () -> {    // UPDATE + COMMIT solta o lock
                            trips[0]++;
                            if (sawFree) {
                                sold[0] = true;
                                owner[0] = id;
                                confirmed[0]++;
                            }
                            latencies.add(loop.now + HALF_RTT - arrive);
                            lockOwner[0] = -1;
                            Runnable next = lockWaiters.poll();
                            if (next != null) next.run();
                        });
                        if (acquired > arrive + HALF_RTT) waited[0]++;
                    };
                    if (lockOwner[0] < 0) {
                        lockOwner[0] = id;
                        critical.run();
                    } else {
                        lockWaiters.add(() -> {
                            lockOwner[0] = id;
                            critical.run();
                        });
                    }
                });
                case OTIMISTA -> loop.at(arrive + HALF_RTT, () -> {
                    trips[0]++;
                    boolean sawFree = !sold[0];
                    int seenVersion = version[0];
                    if (!sawFree) {                                    // já vendido: desiste na hora
                        latencies.add(loop.now + HALF_RTT - arrive);
                        return;
                    }
                    loop.after(HALF_RTT + APP_MS + HALF_RTT, () -> {
                        trips[0]++;
                        if (version[0] == seenVersion) {               // UPDATE ... WHERE version = v
                            sold[0] = true;
                            owner[0] = id;
                            version[0]++;
                            confirmed[0]++;
                        } else {
                            conflicts[0]++;                            // 0 linhas: alguém gravou antes
                        }
                        latencies.add(loop.now + HALF_RTT - arrive);
                    });
                });
                case CONDICIONAL -> loop.at(arrive + HALF_RTT, () -> {
                    trips[0]++;
                    if (!sold[0]) {                                    // UPDATE ... WHERE status = 'FREE'
                        sold[0] = true;
                        owner[0] = id;
                        confirmed[0]++;
                    } else {
                        conflicts[0]++;
                    }
                    latencies.add(loop.now + HALF_RTT - arrive);
                });
            }
        }
        loop.run();
        Collections.sort(latencies);
        return new Result(s, confirmed[0], owner[0], conflicts[0], waited[0], trips[0],
                pct(latencies, 0.50), pct(latencies, 0.99), latencies.get(latencies.size() - 1));
    }

    static double pct(List<Double> sorted, double p) {
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(p * sorted.size())));
    }
}
