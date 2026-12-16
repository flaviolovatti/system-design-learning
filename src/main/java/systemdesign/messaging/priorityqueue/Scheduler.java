package systemdesign.messaging.priorityqueue;

import java.util.List;

/** Política de fila: decide quem entra (admissão) e quem sai primeiro (escalonamento). */
public interface Scheduler {

    /**
     * Oferece uma mensagem. Devolve false se ela for recusada; mensagens já enfileiradas que forem
     * expulsas para abrir espaço vão para {@code evicted}.
     */
    boolean offer(Job j, long now, List<Job> evicted);

    /** Próxima mensagem a servir, ou null se não houver. */
    Job poll(long now);

    int size();

    String name();
}
