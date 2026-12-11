package systemdesign.casestudies.leaderboard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Leaderboard = sorted set, como no Redis: um dicionário membro → pontuação (para achar o jogador em O(1))
 * mais uma skip list ordenada (para top-N e rank em O(log n)).
 *
 * Os nomes dos métodos seguem os comandos do Redis: ZADD, ZINCRBY, ZSCORE, ZREVRANK, ZREVRANGE.
 * O "time" de cada entrada é quando o jogador chegou à pontuação atual: em empate, quem chegou antes fica na frente.
 */
public final class Leaderboard {

    public record Entry(String member, long score, int rank) {
    }

    private record Slot(long score, long time) {
    }

    private final Map<String, Slot> dict = new HashMap<>();
    private final SkipList list;

    public Leaderboard(long seed) {
        this.list = new SkipList(seed);
    }

    /** ZADD: define a pontuação. Mudar a pontuação = tirar da posição antiga e inserir na nova. */
    public void zadd(String member, long score, long time) {
        Slot old = dict.get(member);
        if (old != null) {
            if (old.score() == score) return;
            list.delete(member, old.score(), old.time());
        }
        list.insert(member, score, time);
        dict.put(member, new Slot(score, time));
    }

    /** ZREM: tira o jogador do ranking. */
    public boolean zrem(String member) {
        Slot s = dict.remove(member);
        return s != null && list.delete(member, s.score(), s.time());
    }

    /** ZINCRBY: soma pontos (uma partida ganha, um like). */
    public long zincrby(String member, long delta, long time) {
        Slot old = dict.get(member);
        long score = (old == null ? 0 : old.score()) + delta;
        zadd(member, score, time);
        return score;
    }

    public Long zscore(String member) {
        Slot s = dict.get(member);
        return s == null ? null : s.score();
    }

    /** ZREVRANK: posição, 1 = primeiro (o Redis devolve 0 para o primeiro; aqui, 1 para ler melhor). */
    public int zrevrank(String member) {
        Slot s = dict.get(member);
        return s == null ? 0 : list.rank(member, s.score(), s.time());
    }

    /** ZREVRANGE: {@code count} jogadores a partir da posição {@code start} (1 = primeiro). */
    public List<Entry> zrevrange(int start, int count) {
        List<Entry> out = new ArrayList<>();
        int r = start;
        for (SkipList.Node n : list.range(start, count)) out.add(new Entry(n.member, n.score, r++));
        return out;
    }

    /** Quantos têm mais pontos que {@code score} (ZCOUNT score+1 +inf). */
    public int countAbove(long score) {
        return list.countAbove(score);
    }

    public int size() {
        return dict.size();
    }

    public Map<String, Long> scores() {
        Map<String, Long> m = new HashMap<>();
        dict.forEach((k, v) -> m.put(k, v.score()));
        return m;
    }

    long comparisons() {
        return list.comparisons;
    }

    void resetComparisons() {
        list.comparisons = 0;
    }

    SkipList skipList() {
        return list;
    }

    /** ZUNIONSTORE ... AGGREGATE SUM: junta vários períodos somando a pontuação de cada jogador. */
    public static Leaderboard union(List<Leaderboard> boards, long seed) {
        Map<String, Long> sum = new HashMap<>();
        for (Leaderboard b : boards) b.dict.forEach((k, v) -> sum.merge(k, v.score(), Long::sum));
        Leaderboard u = new Leaderboard(seed);
        sum.forEach((k, v) -> u.zadd(k, v, 0));
        return u;
    }
}
