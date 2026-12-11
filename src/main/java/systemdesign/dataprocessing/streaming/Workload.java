package systemdesign.dataprocessing.streaming;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Cliques de um app de celular, com atrasos realistas (determinístico para uma semente).
 *
 *  - 200 usuários, ~50 cliques/s no total, durante {@code durationMs} de tempo do evento.
 *  - Atraso de rede: 90% chegam em ~50 a 500 ms; 8% demoram segundos (rede ruim, retentativa);
 *    2% ficam offline e chegam de 30 s a 5 min depois.
 *  - Opcional: um "túnel" em que 30% dos usuários ficam sem sinal entre 4:00 e 6:00 e mandam tudo
 *    quando voltam, às 6:00. É o caso clássico que quebra a contagem por tempo de processamento.
 */
final class Workload {

    static final int USERS = 200;

    private Workload() {
    }

    static List<Event> generate(long durationMs, boolean tunnel, long seed) {
        Random rnd = new Random(seed);
        List<Event> out = new ArrayList<>();
        double ratePerMs = 50 / 1000.0;
        double t = 0;
        while (true) {
            t += -Math.log(1 - rnd.nextDouble()) / ratePerMs;          // chegada de Poisson no tempo do evento
            if (t >= durationMs) break;
            long eventTime = (long) t;
            int u = rnd.nextInt(USERS);
            long delay;
            double r = rnd.nextDouble();
            if (r < 0.90) delay = 50 + (long) (-Math.log(1 - rnd.nextDouble()) * 150);
            else if (r < 0.98) delay = (long) (-Math.log(1 - rnd.nextDouble()) * 3_000);
            else delay = 30_000 + (long) (rnd.nextDouble() * 270_000);
            long arrival = eventTime + delay;
            if (tunnel && u < USERS * 3 / 10 && eventTime >= 240_000 && eventTime < 360_000) {
                arrival = Math.max(arrival, 360_000 + (long) (-Math.log(1 - rnd.nextDouble()) * 2_000));
            }
            out.add(new Event("u" + u, eventTime, arrival));
        }
        out.sort(Comparator.comparingLong(Event::arrivalTime).thenComparingLong(Event::eventTime));
        return out;                                                     // na ordem em que o processador vê
    }
}
