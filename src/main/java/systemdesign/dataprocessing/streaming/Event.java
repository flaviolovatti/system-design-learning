package systemdesign.dataprocessing.streaming;

/**
 * Um evento com DOIS tempos.
 *
 *  - eventTime: quando aconteceu (o clique no celular). É o que a análise quer contar.
 *  - arrivalTime: quando chegou ao processador (tempo de processamento). Depende de rede, de o celular
 *    estar offline, de retentativas, de um consumidor parado.
 *
 * O processador vê os eventos na ordem de CHEGADA, que não é a ordem em que aconteceram.
 */
public record Event(String user, long eventTime, long arrivalTime) {

    public long delay() {
        return arrivalTime - eventTime;
    }
}
