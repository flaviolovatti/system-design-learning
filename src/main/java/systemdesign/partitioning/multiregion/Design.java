package systemdesign.partitioning.multiregion;

import java.util.Random;

import static systemdesign.partitioning.multiregion.Regions.*;

/**
 * Os quatro desenhos comparados, com o que cada um custa numa escrita e o que faz numa falha.
 *
 *  - ATIVO_PASSIVO: todas as escritas vão para uma região primária (VA); as outras recebem cópia
 *    assíncrona e servem leituras. Escrita lenta para quem está longe; perde o que não foi copiado
 *    quando a primária cai.
 *  - MULTI_LIDER: cada região aceita escritas e replica para as outras de forma assíncrona.
 *    Escrita local e rápida; escritas concorrentes na mesma chave viram CONFLITO.
 *  - DONO_POR_REGIAO: cada linha tem uma região dona (a do usuário); a escrita vai para a dona.
 *    Rápido para quem está em casa, lento para quem viaja; a linha fica indisponível se a dona cair.
 *  - CONSENSO: um grupo Raft/Paxos (exemplos 11 e 47) com uma réplica por região e líder em VA.
 *    Só confirma com maioria: sem conflitos e sem perda, ao custo de uma ida e volta entre regiões.
 */
enum Design {
    ATIVO_PASSIVO("Ativo-passivo (primária VA)"),
    MULTI_LIDER("Multi-líder (ativo-ativo)"),
    DONO_POR_REGIAO("Dono por região"),
    CONSENSO("Consenso entre regiões (líder VA)");

    static final int PRIMARY = VA, LEADER = VA;
    static final double LOCAL_COMMIT = 2;   // fsync local + processamento (premissa)

    final String label;

    Design(String label) {
        this.label = label;
    }

    /**
     * Latência de uma escrita feita por um usuário que está na região {@code at} sobre uma linha
     * cuja região de casa é {@code home}.
     */
    double writeLatency(int at, int home, Random rnd) {
        return switch (this) {
            case ATIVO_PASSIVO -> (at == PRIMARY ? 0 : rtt(at, PRIMARY, rnd)) + LOCAL_COMMIT;
            case MULTI_LIDER -> LOCAL_COMMIT;
            case DONO_POR_REGIAO -> (at == home ? 0 : rtt(at, home, rnd)) + LOCAL_COMMIT;
            // cliente até o líder + o líder espera a réplica mais próxima confirmar (maioria de 2 de 3)
            case CONSENSO -> (at == LEADER ? 0 : rtt(at, LEADER, rnd)) + rtt(LEADER, nearestTo(LEADER), rnd) + LOCAL_COMMIT;
        };
    }

    static int nearestTo(int a) {
        int best = -1;
        for (int b = 0; b < N; b++) if (b != a && (best < 0 || RTT[a][b] < RTT[a][best])) best = b;
        return best;
    }
}
