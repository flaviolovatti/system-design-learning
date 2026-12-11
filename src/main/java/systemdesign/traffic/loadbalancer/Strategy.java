package systemdesign.traffic.loadbalancer;

import java.util.List;

/**
 * Algoritmo de escolha do backend. Recebe só os candidatos saudáveis: quem tira os
 * doentes da lista é o {@link OutlierDetector}, não a estratégia.
 */
public interface Strategy {

    Backend choose(List<Backend> candidates);

    String name();
}
