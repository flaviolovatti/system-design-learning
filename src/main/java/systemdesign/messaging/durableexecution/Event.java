package systemdesign.messaging.durableexecution;

/**
 * Um evento do histórico de uma execução. O histórico é a única fonte de verdade: o estado do workflow
 * (em que linha do código ele está, o que cada atividade devolveu) é reconstruído relendo esses eventos.
 *
 * @param seq  posição no histórico (1, 2, 3...)
 * @param kind tipo do evento
 * @param cmd  índice do comando do código do workflow a que o evento se refere (-1 se não houver)
 * @param name nome da atividade, do timer, do sinal ou do marcador
 * @param data entrada, resultado, erro ou valor gravado
 * @param time instante do relógio simulado, em ms
 */
public record Event(int seq, Kind kind, int cmd, String name, String data, long time) {

    public enum Kind {
        WORKFLOW_STARTED, ACTIVITY_SCHEDULED, ACTIVITY_COMPLETED, ACTIVITY_FAILED, ACTIVITY_TIMED_OUT,
        TIMER_STARTED, TIMER_FIRED, TIMER_CANCELED, SIGNAL_RECEIVED, MARKER_RECORDED,
        WORKFLOW_COMPLETED, WORKFLOW_FAILED, CONTINUED_AS_NEW;

        /** Eventos que o código do workflow produz e que o replay precisa reencontrar na mesma ordem. */
        boolean isCommand() {
            return this == ACTIVITY_SCHEDULED || this == TIMER_STARTED || this == MARKER_RECORDED;
        }
    }
}
