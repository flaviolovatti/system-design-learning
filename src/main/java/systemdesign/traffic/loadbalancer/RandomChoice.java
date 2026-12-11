package systemdesign.traffic.loadbalancer;

import java.util.List;
import java.util.random.RandomGenerator;

/**
 * RANDOM: escolhe um backend ao acaso.
 *
 * Na média é tão justo quanto o round robin e não precisa de estado compartilhado: vários
 * LBs independentes, cada um sorteando, não se atrapalham. Tem o mesmo defeito do round
 * robin: um backend lento recebe a mesma fatia que os rápidos.
 */
public final class RandomChoice implements Strategy {

    private final RandomGenerator random;

    public RandomChoice(RandomGenerator random) {
        this.random = random;
    }

    @Override
    public Backend choose(List<Backend> candidates) {
        return candidates.get(random.nextInt(candidates.size()));
    }

    @Override
    public String name() {
        return "Random";
    }
}
