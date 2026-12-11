package systemdesign.traffic.loadbalancer;

import java.util.List;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;

/**
 * POWER OF TWO CHOICES (P2C): sorteia 2 backends e fica com o menos carregado dos dois.
 *
 * Parece pouco, mas é um dos resultados mais famosos de balanceamento (Mitzenmacher):
 * com N servidores, a fila máxima cai de O(log N / log log N) no random puro para
 * O(log log N) só por olhar DOIS candidatos em vez de um. Olhar 3, 4 ou todos ganha pouco.
 *
 * Vantagens sobre least connections:
 *  - O(1): não varre todos os backends.
 *  - Robusto a informação atrasada: como cada escolha compara um par sorteado, o backend
 *    "menos carregado" só ganha quando aparece no sorteio. Não há manada.
 *  - Ainda evita o backend lento: ele perde toda comparação em que aparece.
 *
 * É o padrão do Envoy (LEAST_REQUEST) e do Linkerd, e o que o Twitter usava no Finagle.
 */
public final class PowerOfTwoChoices implements Strategy {

    private final ToIntFunction<Backend> load;
    private final RandomGenerator random;

    public PowerOfTwoChoices(ToIntFunction<Backend> load, RandomGenerator random) {
        this.load = load;
        this.random = random;
    }

    @Override
    public Backend choose(List<Backend> candidates) {
        int n = candidates.size();
        if (n == 1) return candidates.get(0);
        int i = random.nextInt(n);
        int j = random.nextInt(n - 1);
        if (j >= i) j++;                                   // dois índices distintos
        Backend a = candidates.get(i), b = candidates.get(j);
        return load.applyAsInt(a) <= load.applyAsInt(b) ? a : b;
    }

    @Override
    public String name() {
        return "Power of two (P2C)";
    }
}
