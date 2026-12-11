package systemdesign.traffic.discovery;

/**
 * Uma instância de um serviço: um processo com um IP que pode mudar a cada deploy ou troca de máquina.
 *
 *  - {@code up}: o processo está no ar. Requisições para uma instância fora do ar falham (conexão recusada ou timeout).
 *  - {@code inflight}: requisições em andamento. Se o processo morre, todas elas se perdem.
 *  - {@code generation}: muda quando o processo morre, para que uma resposta agendada antes da morte
 *    saiba que não chegou a acontecer.
 */
final class Instance {

    final int id;
    final String ip;
    final String zone;
    boolean up = true;
    int inflight;
    int generation;
    long served;

    Instance(int id, String ip, String zone) {
        this.id = id;
        this.ip = ip;
        this.zone = zone;
    }

    /** O processo morre de uma vez: devolve quantas requisições em andamento se perderam. */
    int kill() {
        up = false;
        generation++;
        int lost = inflight;
        inflight = 0;
        return lost;
    }

    @Override
    public String toString() {
        return "i" + id + "@" + ip;
    }
}
