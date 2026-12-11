package systemdesign.traffic.loadbalancer;

import java.util.List;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;

/**
 * LEAST CONNECTIONS: manda para quem tem menos requisições em andamento.
 *
 * Adapta-se sozinho a backends lentos: um servidor lento demora para devolver as
 * requisições, o contador dele fica alto e ele passa a receber menos.
 *
 * Detalhes que importam:
 *  - Empates são desfeitos ao acaso (reservoir sampling). Desempatar sempre pelo primeiro
 *    da lista faria o backend A receber todas as requisições quando todos estão em 0.
 *  - A carga vem de uma função ({@code load}), normalmente {@code Backend::active}.
 *    No Cenário 3 do demo ela vem de um snapshot ATRASADO, como acontece quando vários LBs
 *    compartilham informação de carga. Aí least connections tem um problema sério: todos
 *    veem o mesmo "menos carregado" e mandam tudo para ele ao mesmo tempo (efeito manada).
 */
public final class LeastConnections implements Strategy {

    private final ToIntFunction<Backend> load;
    private final RandomGenerator random;

    public LeastConnections(ToIntFunction<Backend> load, RandomGenerator random) {
        this.load = load;
        this.random = random;
    }

    @Override
    public Backend choose(List<Backend> candidates) {
        Backend best = null;
        int bestLoad = Integer.MAX_VALUE, ties = 0;
        for (Backend b : candidates) {
            int l = load.applyAsInt(b);
            if (l < bestLoad) {
                best = b;
                bestLoad = l;
                ties = 1;
            } else if (l == bestLoad && random.nextInt(++ties) == 0) {
                best = b;   // cada empatado tem chance 1/ties de ficar com a vaga
            }
        }
        return best;
    }

    @Override
    public String name() {
        return "Least connections";
    }
}
