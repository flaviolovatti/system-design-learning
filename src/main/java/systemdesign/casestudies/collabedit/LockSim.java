package systemdesign.casestudies.collabedit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Random;

/**
 * Edição com lock: antes de digitar, o editor pede o lock (do documento ou de um parágrafo) ao servidor.
 * Pedir custa uma ida e volta; se outro está com o lock, espera na fila. Ao terminar a rajada de
 * digitação, solta o lock (mais uma mensagem). Nada diverge, porque só um escreve por vez, mas a espera
 * aparece para quem digita.
 *
 * Carga: cada editor alterna pausas de 1 a 4 s com rajadas de 5 a 20 caracteres a 5 por segundo.
 */
final class LockSim {

    record Result(int bursts, int waited, double meanWaitMs, double p95WaitMs) {
    }

    static Result run(int editors, int locks, double latencyMs, double durationMs, long seed) {
        Net net = new Net(seed);
        Random rnd = new Random(seed + 1);
        boolean[] held = new boolean[locks];
        List<Deque<Runnable>> waiting = new ArrayList<>();
        for (int i = 0; i < locks; i++) waiting.add(new ArrayDeque<>());
        List<Double> waits = new ArrayList<>();
        int[] waited = {0};
        for (int e = 0; e < editors; e++) {
            int ed = e;
            Runnable[] next = new Runnable[1];
            next[0] = () -> {
                if (net.now > durationMs) return;
                int lock = rnd.nextInt(locks);
                int chars = 5 + rnd.nextInt(16);
                double wantAt = net.now;
                Runnable grant = () -> {
                    double start = net.now + latencyMs;                  // a resposta "lock concedido" chega
                    double wait = start - wantAt;
                    waits.add(wait);
                    if (wait > 2 * latencyMs + 1e-6) waited[0]++;
                    double typing = chars * 200.0;
                    net.at(start + typing + latencyMs, () -> {            // o "solte o lock" chega ao servidor
                        Runnable w = waiting.get(lock).pollFirst();
                        if (w != null) w.run();
                        else held[lock] = false;
                    });
                    net.at(start + typing + 1000 + rnd.nextInt(3000), next[0]);
                };
                net.after(latencyMs, () -> {                              // o pedido chega ao servidor
                    if (!held[lock]) {
                        held[lock] = true;
                        grant.run();
                    } else waiting.get(lock).addLast(grant);
                });
            };
            net.at(rnd.nextInt(3000), next[0]);
        }
        net.run();
        Collections.sort(waits);
        double mean = waits.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        return new Result(waits.size(), waited[0], mean, waits.get((int) (waits.size() * 0.95)));
    }
}
