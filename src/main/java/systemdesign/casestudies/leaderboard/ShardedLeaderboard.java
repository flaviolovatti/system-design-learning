package systemdesign.casestudies.leaderboard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Leaderboard maior que um nó: os jogadores divididos em shards.
 *
 *  - POR JOGADOR (hash do id): carga uniforme. Top-N = pedir o top-N a cada shard e juntar (K × N candidatos;
 *    o N-ésimo global com certeza está no top-N do seu shard). Rank exato = somar, em cada shard, quantos têm
 *    mais pontos: uma consulta por shard, a cada pedido de rank.
 *  - POR FAIXA DE PONTOS: rank = tamanhos das faixas acima + rank dentro da faixa, uma consulta só. Mas a
 *    distribuição de pontos é muito desigual (a maioria tem pouco), então as faixas ficam desbalanceadas, e
 *    um jogador que sobe de faixa precisa MUDAR de shard.
 */
final class ShardedLeaderboard {

    final List<Leaderboard> shards = new ArrayList<>();
    private final long[] rangeStarts;   // null = por jogador; senão, faixa i = [rangeStarts[i], rangeStarts[i+1])
    long crossShardMoves;
    final long[] writes;
    long queries;

    private ShardedLeaderboard(int k, long[] rangeStarts) {
        for (int i = 0; i < k; i++) shards.add(new Leaderboard(100 + i));
        this.rangeStarts = rangeStarts;
        this.writes = new long[k];
    }

    static ShardedLeaderboard byPlayer(int k) {
        return new ShardedLeaderboard(k, null);
    }

    static ShardedLeaderboard byScoreRange(long[] rangeStarts) {
        return new ShardedLeaderboard(rangeStarts.length, rangeStarts);
    }

    private int shardFor(String member, long score) {
        if (rangeStarts == null) return Math.floorMod(member.hashCode() * 0x9E3779B1, shards.size());
        int s = 0;
        for (int i = 0; i < rangeStarts.length; i++) if (score >= rangeStarts[i]) s = i;
        return s;
    }

    void zadd(String member, long score, long time, Long oldScore) {
        int target = shardFor(member, score);
        if (rangeStarts != null && oldScore != null) {
            int from = shardFor(member, oldScore);
            if (from != target) {
                crossShardMoves++;
                shards.get(from).zrem(member);      // subiu de faixa: sai de um shard e entra em outro
            }
        }
        shards.get(target).zadd(member, score, time);
        writes[target]++;
    }

    /** Top-N juntando o top-N de cada shard. */
    List<Leaderboard.Entry> top(int n) {
        List<Leaderboard.Entry> all = new ArrayList<>();
        for (Leaderboard s : shards) {
            queries++;
            all.addAll(s.zrevrange(1, n));
        }
        all.sort(Comparator.comparingLong(Leaderboard.Entry::score).reversed());
        List<Leaderboard.Entry> out = new ArrayList<>();
        for (int i = 0; i < Math.min(n, all.size()); i++) out.add(new Leaderboard.Entry(all.get(i).member(), all.get(i).score(), i + 1));
        return out;
    }

    /** Rank exato (por pontuação estrita: empates contam como "mesma posição"). */
    int rankByScore(long score) {
        if (rangeStarts == null) {
            int above = 0;
            for (Leaderboard s : shards) {
                queries++;
                above += s.countAbove(score);
            }
            return above + 1;
        }
        int sh = shardFor("", score), above = 0;
        for (int i = sh + 1; i < shards.size(); i++) above += shards.get(i).size();   // tamanhos: metadado barato
        queries++;
        return above + shards.get(sh).countAbove(score) + 1;
    }

    int[] sizes() {
        return shards.stream().mapToInt(Leaderboard::size).toArray();
    }
}
