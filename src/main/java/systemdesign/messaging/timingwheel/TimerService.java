package systemdesign.messaging.timingwheel;

/**
 * Um serviço de timers com relógio simulado: agenda, cancela e, quando o tempo avança, dispara
 * os timers vencidos.
 *
 * {@link #ops()} conta o trabalho de cada estrutura de um jeito comparável: comparações e
 * deslocamentos de elementos (lista e heap), visitas a ticks e a entradas de bucket (rodas).
 * Contar passos é estável; medir tempo de CPU varia de máquina para máquina e de execução para execução.
 */
interface TimerService {

    TimerTask schedule(long id, long deadline, Runnable action);

    void cancel(TimerTask t);

    /** Avança o relógio até {@code now} e dispara tudo que venceu. */
    void advanceTo(long now);

    /** Timers guardados na estrutura agora (inclui cancelados que ainda não saíram, no heap preguiçoso). */
    int size();

    long ops();

    String name();
}
