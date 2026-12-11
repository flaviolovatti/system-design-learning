package systemdesign.partitioning.paxos;

/**
 * Acceptor de Paxos de decisão única (single-decree). É a memória do protocolo.
 *
 * Guarda só três coisas, e precisa gravá-las em disco ANTES de responder:
 *  - {@code promised}: o maior número de proposta que prometeu respeitar;
 *  - {@code acceptedBallot} e {@code acceptedValue}: a última proposta que aceitou.
 *
 * Duas regras:
 *  1. prepare(n): se n &gt; promised, promete ignorar tudo abaixo de n e conta o que já aceitou.
 *  2. accept(n, v): aceita se n &gt;= promised (ninguém com número maior apareceu depois da promessa).
 *
 * Os métodos são puros (sem rede): a rede simulada só chama e leva a resposta de volta.
 */
final class Acceptor {

    /** Resposta ao prepare: ok (promessa) ou recusa, com o que já foi aceito e a maior promessa feita. */
    record Promise(boolean ok, long promised, long acceptedBallot, String acceptedValue) {
    }

    final String name;
    long promised = -1;
    long acceptedBallot = -1;
    String acceptedValue;

    Acceptor(String name) {
        this.name = name;
    }

    Promise prepare(long ballot) {
        if (ballot > promised) {
            promised = ballot;                          // (gravado em disco antes de responder)
            return new Promise(true, promised, acceptedBallot, acceptedValue);
        }
        return new Promise(false, promised, acceptedBallot, acceptedValue);
    }

    boolean accept(long ballot, String value) {
        if (ballot >= promised) {
            promised = ballot;
            acceptedBallot = ballot;                    // (gravado em disco antes de responder)
            acceptedValue = value;
            return true;
        }
        return false;
    }

    /** Volta de um crash SEM ter gravado o estado: o bug que a demo usa para mostrar por que o disco importa. */
    void amnesia() {
        promised = -1;
        acceptedBallot = -1;
        acceptedValue = null;
    }

    static String ballot(long b) {
        return b < 0 ? "—" : (b / 10) + "." + (b % 10);
    }

    @Override
    public String toString() {
        return name + "{prometeu " + ballot(promised) + ", aceitou " + (acceptedValue == null ? "nada" : ballot(acceptedBallot) + "=" + acceptedValue) + "}";
    }
}
