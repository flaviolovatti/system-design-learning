package systemdesign.traffic.loadbalancer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * WEIGHTED ROUND ROBIN "suave" — o algoritmo usado pelo NGINX.
 *
 * Com pesos A=5, B=1, C=1, o ingênuo seria A A A A A B C: uma rajada de 5 seguidas em A.
 * O suave intercala: A A B A C A A. Mesma proporção, sem rajadas.
 *
 * A cada escolha:
 *   1. todo candidato ganha "current += peso";
 *   2. vence quem tiver o maior current;
 *   3. o vencedor paga "current −= soma dos pesos".
 *
 * Bom quando você CONHECE a capacidade de cada máquina (instâncias de tamanhos diferentes).
 * Continua cego para lentidão inesperada: o peso é configurado, não medido.
 */
public final class SmoothWeightedRoundRobin implements Strategy {

    private final Map<String, Integer> current = new HashMap<>();

    @Override
    public synchronized Backend choose(List<Backend> candidates) {
        Backend best = null;
        int total = 0;
        for (Backend b : candidates) {
            int c = current.merge(b.id(), b.weight(), Integer::sum);    // passo 1
            total += b.weight();
            if (best == null || c > current.get(best.id())) best = b;   // passo 2
        }
        current.merge(best.id(), -total, Integer::sum);                  // passo 3
        return best;
    }

    @Override
    public String name() {
        return "Weighted RR";
    }
}
