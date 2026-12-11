package systemdesign.casestudies.leaderboard;

/**
 * Rank aproximado com memória fixa: um contador por faixa de pontos.
 *
 * "Você está em 48.213º" raramente precisa ser exato para quem está longe do topo; "você está entre os 5%
 * melhores" basta. Com B faixas, o rank estimado de quem tem s pontos é a quantidade estimada de jogadores com
 * MAIS de s pontos, + 1: as faixas inteiras acima, mais uma fração da faixa onde fica s + 1, supondo os
 * jogadores espalhados por igual entre os valores inteiros daquela faixa. Atualizar é mexer em dois contadores.
 *
 * As faixas são logarítmicas (acompanham a cauda longa: muita gente embaixo) e cada uma sabe o menor inteiro
 * que contém. Perto do mínimo, uma faixa cobre um valor só, e ali a estimativa é exata; lá em cima, uma faixa
 * cobre milhares de pontos com poucos jogadores, e a suposição de "espalhados por igual" é a que mais erra.
 */
final class ScoreHistogram {

    private final long[] counts;
    /** lo[b] = menor pontuação inteira da faixa b; lo[B] = maxScore + 1. Faixas com lo[b] == lo[b+1] ficam vazias. */
    private final long[] lo;

    ScoreHistogram(int buckets, long maxScore) {
        this.counts = new long[buckets];
        this.lo = new long[buckets + 1];
        double logMax = Math.log1p(maxScore);
        for (int b = 0; b < buckets; b++) lo[b] = (long) Math.ceil(Math.expm1((double) b / buckets * logMax));
        lo[buckets] = maxScore + 1;
    }

    /** A última faixa cujo início é <= score (pula as faixas vazias). */
    private int bucket(long score) {
        int a = 0, z = counts.length - 1;
        while (a < z) {
            int m = (a + z + 1) >>> 1;
            if (lo[m] <= score) a = m; else z = m - 1;
        }
        return a;
    }

    void add(long score) {
        counts[bucket(score)]++;
    }

    void remove(long score) {
        counts[bucket(score)]--;
    }

    /** Rank estimado (1 = primeiro). */
    double estimateRank(long score) {
        long v = score + 1;                              // quem tem MAIS que score tem pelo menos score + 1
        int b = bucket(v);
        double above = 0;
        for (int i = counts.length - 1; i > b; i--) above += counts[i];
        double fraction = (double) (lo[b + 1] - v) / (lo[b + 1] - lo[b]);   // valores da faixa que são >= v
        return above + counts[b] * Math.max(0, fraction) + 1;
    }

    int buckets() {
        return counts.length;
    }
}
