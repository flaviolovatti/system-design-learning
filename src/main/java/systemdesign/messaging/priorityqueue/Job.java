package systemdesign.messaging.priorityqueue;

/**
 * Uma mensagem na fila.
 *
 * @param seq     ordem global de chegada (desempate FIFO)
 * @param flow    índice do fluxo que a gerou (para as métricas)
 * @param cls     classe de prioridade: 0 é a mais alta
 * @param tenant  cliente dono da mensagem
 * @param arrival instante de chegada, em ms
 * @param cost    tempo de serviço, em ms
 */
public record Job(long seq, int flow, int cls, int tenant, long arrival, int cost) {
}
