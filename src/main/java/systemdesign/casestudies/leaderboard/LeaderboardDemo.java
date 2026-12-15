package systemdesign.casestudies.leaderboard;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Estudo de caso: leaderboard em tempo real, em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/36-leaderboard.html.
 */
public class LeaderboardDemo {

    static final int N = 1_000_000;
    static final long MAX_SCORE = 5_000_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_basics();
        scenario2_naiveVsIndexVsSkipList();
        scenario3_skipListInside();
        scenario4_windows();
        scenario5_sharding();
        scenario6_approximateRank();
        scenario7_friends();
    }

    /** ZINCRBY, top-N, rank e o desempate por quem chegou primeiro. */
    static void scenario1_basics() {
        title("Cenário 1 — Os comandos de um leaderboard (sorted set) e o desempate");
        Leaderboard lb = new Leaderboard(1);
        String[][] events = {{"ana", "120"}, {"bia", "300"}, {"caio", "80"}, {"duda", "250"}, {"eva", "180"}, {"fabio", "300"},
                {"caio", "150"}, {"ana", "180"}, {"gabi", "90"}, {"duda", "50"}};
        long t = 0;
        for (String[] e : events) {
            t += 1000;
            long score = lb.zincrby(e[0], Long.parseLong(e[1]), t);
            System.out.printf("  t=%2d s  ZINCRBY placar %-5s +%-3s → %3d pontos · posição %d%n", t / 1000, e[0], e[1], score, lb.zrevrank(e[0]));
        }
        System.out.println("  ZREVRANGE placar 0 4 (top 5):");
        for (Leaderboard.Entry e : lb.zrevrange(1, 5)) System.out.printf("    %dº  %-5s %3d%n", e.rank(), e.member(), e.score());
        System.out.printf("  ZREVRANK placar gabi → %dº de %d%n", lb.zrevrank("gabi"), lb.size());
        System.out.println("  » Bia, Fábio, Ana e Duda empatam com 300. A ordem é de quem chegou a 300 primeiro (t=2, 6, 8 e 10 s).");
    }

    /** 1 milhão de jogadores: tabela sem índice, índice ordenado sem contagem e skip list com span. */
    static void scenario2_naiveVsIndexVsSkipList() {
        title("Cenário 2 — 1 milhão de jogadores: quanto custa cada operação");
        Random rnd = new Random(2);
        List<String> players = new ArrayList<>(N);
        long[] scores = new long[N];
        for (int i = 0; i < N; i++) {
            players.add("jogador-" + i);
            scores[i] = paretoScore(rnd);
        }
        Baselines.Naive naive = new Baselines.Naive();
        Baselines.OrderedIndex index = new Baselines.OrderedIndex();
        Leaderboard skip = new Leaderboard(3);
        for (int i = 0; i < N; i++) {
            naive.zadd(players.get(i), scores[i], i);
            index.zadd(players.get(i), scores[i], i);
            skip.zadd(players.get(i), scores[i], i);
        }
        long t = N;
        // atualização
        double upNaive = timeMicros(100_000, k -> naive.zadd(players.get(k % N), scores[k % N] + 10, k), rnd);
        double upIndex = timeMicros(100_000, k -> index.zadd(players.get(k % N), scores[k % N] + 10, k), rnd);
        double upSkip = timeMicros(100_000, k -> skip.zincrby(players.get(k % N), 10, N + k), rnd);
        skip.resetComparisons();
        for (int k = 0; k < 100_000; k++) skip.zincrby(players.get(rnd.nextInt(N)), 10, 2L * N + k);
        double cmpUpdate = skip.comparisons() / 100_000.0;
        // top-10
        double topNaive = timeMicros(20, k -> naive.top(10), rnd);
        naive.comparisons = 0;
        naive.top(10);
        double cmpTopNaive = naive.comparisons;
        double topIndex = timeMicros(10_000, k -> index.top(10), rnd);
        double topSkip = timeMicros(10_000, k -> skip.zrevrange(1, 10), rnd);
        skip.resetComparisons();
        skip.zrevrange(1, 10);
        double cmpTopSkip = skip.comparisons();
        // rank
        double rankNaive = timeMicros(20, k -> naive.rank(players.get(k)), rnd);
        naive.comparisons = 0;
        naive.rank(players.get(7));
        double cmpRankNaive = naive.comparisons;
        double rankIndex = timeMicros(20, k -> index.rank(players.get(k)), rnd);
        double rankSkip = timeMicros(100_000, k -> skip.zrevrank(players.get(k)), rnd);
        skip.resetComparisons();
        for (int k = 0; k < 100_000; k++) skip.zrevrank(players.get(rnd.nextInt(N)));
        double cmpRankSkip = skip.comparisons() / 100_000.0;

        System.out.printf("  %-40s %14s %14s %16s%n", "", "atualizar", "top-10", "\"minha posição\"");
        System.out.printf("  %-40s %11.2f µs %11.0f µs %13.0f µs%n", "tabela sem índice (COUNT / ORDER BY)", upNaive, topNaive, rankNaive);
        System.out.printf("  %-40s %11.2f µs %11.2f µs %13.0f µs%n", "índice ordenado sem contagem (TreeMap)", upIndex, topIndex, rankIndex);
        System.out.printf("  %-40s %11.2f µs %11.2f µs %13.2f µs%n", "skip list com span (sorted set)", upSkip, topSkip, rankSkip);
        System.out.printf("  comparações por operação: sem índice %s (top-10) e %s (rank) · skip list %.0f (atualizar), %.0f (top-10), %.0f (rank)%n",
                fmt((long) cmpTopNaive), fmt((long) cmpRankNaive), cmpUpdate, cmpTopSkip, cmpRankSkip);
        System.out.printf("  log₂(1 milhão) = %.1f%n", Math.log(N) / Math.log(2));
        System.out.println("  » Sem índice, escrever é barato e TODA leitura varre 1 milhão de linhas.");
        System.out.println("  » O índice ordenado resolve o top-10, mas não sabe contar quem vem antes: \"minha posição\" continua O(n).");
        System.out.println("  » A skip list com span faz as três em O(log n): o span de cada atalho é a contagem que faltava.");
        System.out.println("  (tempos nesta máquina, Java em memória; a ordem de grandeza é o que importa)");
    }

    /** Por dentro da skip list: alturas aleatórias, ponteiros por nó e comparações por busca. */
    static void scenario3_skipListInside() {
        title("Cenário 3 — Por dentro da skip list (1 milhão de nós, p = 1/4, como no Redis)");
        Leaderboard lb = new Leaderboard(4);
        Random rnd = new Random(5);
        for (int i = 0; i < N; i++) lb.zadd("j" + i, paretoScore(rnd), i);
        SkipList sl = lb.skipList();
        long[] h = sl.heightHistogram();
        System.out.printf("  níveis usados: %d%n", sl.levels());
        System.out.printf("  %8s %12s %14s%n", "altura", "nós", "esperado");
        long pointers = 0;
        for (int i = 1; i <= sl.levels(); i++) {
            pointers += h[i] * i;
            double expected = N * 0.75 * Math.pow(0.25, i - 1);
            if (h[i] > 0 || expected >= 1) System.out.printf("  %8d %12s %14s%n", i, fmt(h[i]), fmt(Math.round(expected)));
        }
        System.out.printf("  ponteiros por nó: %.3f (teoria 1/(1−p) = 1,333)%n", (double) pointers / N);
        lb.resetComparisons();
        for (int i = 0; i < 100_000; i++) lb.zrevrank("j" + rnd.nextInt(N));
        System.out.printf("  comparações por ZREVRANK: %.1f (média de 100 mil) · esperado (1/p)·log₁/ₚ n = %.1f · log₂ n = %.1f%n",
                lb.comparisons() / 100_000.0, 4 * Math.log(N) / Math.log(4), Math.log(N) / Math.log(2));
        System.out.println("  » Nenhum rebalanceamento: cada nó sorteia a altura ao nascer, e a estrutura fica equilibrada em média.");
        System.out.println("  » Com p = 1/4, cada nó tem 1,33 ponteiro em média (uma árvore tem 2 filhos por nó), ao preço de ~2x mais");
        System.out.println("    comparações que uma árvore balanceada: em cada nível, anda-se ~4 nós antes de descer.");
    }

    /** Ranking do dia e da semana: um conjunto por período. */
    static void scenario4_windows() {
        title("Cenário 4 — Janelas: ranking do dia e da semana (100 mil jogadores, 7 dias)");
        Random rnd = new Random(6);
        List<Leaderboard> days = new ArrayList<>();
        long writes = 0;
        for (int d = 0; d < 7; d++) {
            Leaderboard day = new Leaderboard(10 + d);
            for (int g = 0; g < 300_000; g++) {
                int p = (int) (Math.abs(rnd.nextGaussian()) * 30_000) % 100_000;   // poucos jogam muito, muitos jogam pouco
                day.zincrby("j" + p, 1 + rnd.nextInt(50), g);
                writes++;
            }
            days.add(day);
        }
        long t0 = System.nanoTime();
        Leaderboard week = Leaderboard.union(days, 99);
        double unionMs = (System.nanoTime() - t0) / 1e6;
        int inputs = days.stream().mapToInt(Leaderboard::size).sum();
        System.out.printf("  7 conjuntos diários (ranking:2026-12-04 ... ranking:2026-12-10), %s ZINCRBY%n", fmt(writes));
        System.out.printf("  jogadores por dia: %s a %s · na semana: %s%n", fmt(days.stream().mapToInt(Leaderboard::size).min().orElse(0)),
                fmt(days.stream().mapToInt(Leaderboard::size).max().orElse(0)), fmt(week.size()));
        System.out.printf("  ZUNIONSTORE semana 7 dias AGGREGATE SUM: %s entradas lidas, %.0f ms%n", fmt(inputs), unionMs);
        System.out.println("  top 3 do dia 10/12 × top 3 da semana:");
        List<Leaderboard.Entry> d7 = days.get(6).zrevrange(1, 3), w = week.zrevrange(1, 3);
        for (int i = 0; i < 3; i++) System.out.printf("    %dº  dia: %-7s %6s   semana: %-7s %7s%n", i + 1, d7.get(i).member(), fmt(d7.get(i).score()), w.get(i).member(), fmt(w.get(i).score()));
        System.out.println("  » Um conjunto por dia: expirar o dia mais antigo é apagar uma chave (EXPIRE), não 100 mil decrementos.");
        System.out.println("  » A semana é derivada dos dias (e pode ser recalculada de hora em hora); escrever em 2 conjuntos a cada partida também funciona.");
    }

    /** Quando 1 milhão não cabe (ou não aguenta a carga) num nó só. */
    static void scenario5_sharding() {
        title("Cenário 5 — Dividindo em 8 shards: por jogador × por faixa de pontos");
        Random rnd = new Random(7);
        ShardedLeaderboard byPlayer = ShardedLeaderboard.byPlayer(8);
        long[] starts = {0, 20, 40, 80, 160, 400, 1_500, 10_000};
        ShardedLeaderboard byRange = ShardedLeaderboard.byScoreRange(starts);
        Leaderboard global = new Leaderboard(8);
        Map<String, Long> score = new HashMap<>();
        for (int i = 0; i < N; i++) {
            String m = "j" + i;
            long s = paretoScore(rnd);
            score.put(m, s);
            byPlayer.zadd(m, s, i, null);
            byRange.zadd(m, s, i, null);
            global.zadd(m, s, i);
        }
        System.out.printf("  jogadores por shard, por jogador:      %s%n", Arrays.toString(byPlayer.sizes()));
        System.out.printf("  jogadores por shard, por faixa:        %s%n", Arrays.toString(byRange.sizes()));
        System.out.printf("    (faixas de pontos começando em %s)%n", Arrays.toString(starts));
        Arrays.fill(byPlayer.writes, 0);
        Arrays.fill(byRange.writes, 0);
        for (int k = 0; k < 200_000; k++) {
            String m = "j" + rnd.nextInt(N);
            long old = score.get(m), now = old + 5 + rnd.nextInt(30);
            score.put(m, now);
            byPlayer.zadd(m, now, N + k, old);
            byRange.zadd(m, now, N + k, old);
            global.zadd(m, now, N + k);
        }
        System.out.printf("  200 mil partidas: escritas por shard (por jogador) %s%n", Arrays.toString(byPlayer.writes));
        System.out.printf("                    escritas por shard (por faixa)   %s · %s jogadores mudaram de shard%n", Arrays.toString(byRange.writes), fmt(byRange.crossShardMoves));
        List<Leaderboard.Entry> topSharded = byPlayer.top(10), topGlobal = global.zrevrange(1, 10);
        boolean same = true;
        for (int i = 0; i < 10; i++) same &= topSharded.get(i).score() == topGlobal.get(i).score();
        System.out.printf("  top-10 juntando o top-10 de cada shard (80 candidatos) = top-10 global: %s%n", same ? "sim" : "NÃO");
        byPlayer.queries = 0;
        byRange.queries = 0;
        String probe = "j123456";
        int r1 = byPlayer.rankByScore(score.get(probe)), r2 = byRange.rankByScore(score.get(probe));
        System.out.printf("  posição de %s (%s pontos): por jogador %s (%d shards consultados) · por faixa %s (%d shard) · global %s%n",
                probe, fmt(score.get(probe)), fmt(r1), byPlayer.queries, fmt(r2), byRange.queries, fmt(global.countAbove(score.get(probe)) + 1));
        System.out.println("  » Por jogador: carga igual em todos, e cada \"minha posição\" consulta os 8 shards.");
        int[] rs = byRange.sizes();
        long low = rs[0] + rs[1] + rs[2], lowW = byRange.writes[0] + byRange.writes[1] + byRange.writes[2];
        System.out.printf("  » Por faixa: uma consulta só, mas as 3 faixas de baixo têm %.0f%% dos jogadores e %.0f%% das escritas,%n", 100.0 * low / N, 100.0 * lowW / 200_000);
        System.out.printf("    e %.0f%% das partidas fizeram o jogador mudar de shard (sair de um, entrar em outro).%n", 100.0 * byRange.crossShardMoves / 200_000);
    }

    /** "Você está entre os 3% melhores": rank aproximado com 1.000 contadores. */
    static void scenario6_approximateRank() {
        title("Cenário 6 — Rank aproximado com um histograma de faixas (1 milhão de jogadores)");
        Random rnd = new Random(8);
        long[] scores = new long[N];
        Leaderboard exact = new Leaderboard(9);
        for (int i = 0; i < N; i++) {
            scores[i] = paretoScore(rnd);
            exact.zadd("j" + i, scores[i], i);
        }
        System.out.printf("  %10s %12s %22s %22s%n", "faixas", "memória", "erro relativo mediano", "erro relativo p99");
        for (int b : new int[]{100, 1_000, 10_000}) {
            ScoreHistogram hist = new ScoreHistogram(b, MAX_SCORE);
            for (long s : scores) hist.add(s);
            double[] errs = new double[10_000];
            for (int q = 0; q < errs.length; q++) {
                long s = scores[rnd.nextInt(N)];
                double real = exact.countAbove(s) + 1;
                errs[q] = Math.abs(hist.estimateRank(s) - real) / real;
            }
            Arrays.sort(errs);
            System.out.printf("  %10s %12s %21.2f%% %21.1f%%%n", fmt(b), kb(b * 8L), 100 * errs[errs.length / 2], 100 * errs[(int) (errs.length * 0.99)]);
        }
        ScoreHistogram hist = new ScoreHistogram(1_000, MAX_SCORE);
        for (long s : scores) hist.add(s);
        List<Leaderboard.Entry> top = exact.zrevrange(1, 1_000);
        System.out.println("  perto do topo (1.000 faixas):");
        for (int r : new int[]{1, 10, 100, 1_000}) {
            Leaderboard.Entry e = top.get(r - 1);
            System.out.printf("    real %5sº (%s pontos) → estimado %.0fº%n", fmt(r), fmt(e.score()), hist.estimateRank(e.score()));
        }
        System.out.println("  » Embaixo, onde está quase todo mundo, cada faixa cobre um valor só e a estimativa é exata. O erro vem das faixas largas,");
        System.out.println("    onde se supõe os jogadores espalhados por igual entre os valores: com 100 faixas, 0,57% na mediana.");
        System.out.println("  » Atualizar = mexer em 2 contadores; o histograma de 8 KB pode ficar em todo servidor de API, sem índice nenhum.");
        System.out.println("  » O erro depende da distribuição: com poucos jogadores numa faixa larga (o topo de verdade), o comum é manter o top-10 mil exato.");
    }

    /** Ranking entre amigos: não é um recorte do global, é um conjunto pequeno. */
    static void scenario7_friends() {
        title("Cenário 7 — Ranking entre amigos (1 milhão de jogadores, 300 amigos)");
        Random rnd = new Random(9);
        Leaderboard global = new Leaderboard(10);
        for (int i = 0; i < N; i++) global.zadd("j" + i, paretoScore(rnd), i);
        List<String> friends = new ArrayList<>();
        for (int i = 0; i < 300; i++) friends.add("j" + rnd.nextInt(N));
        List<Map.Entry<String, Long>> ranked = null;
        long t0 = 0;
        for (int rep = 0; rep < 1_100; rep++) {                                             // 100 de aquecimento, 1.000 medidas
            if (rep == 100) t0 = System.nanoTime();
            ranked = new ArrayList<>();
            for (String f : friends) ranked.add(Map.entry(f, global.zscore(f)));            // ZMSCORE
            ranked.sort(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()));
        }
        double us = (System.nanoTime() - t0) / 1e3 / 1_000;
        System.out.printf("  ZMSCORE de 300 amigos + ordenar: %.0f µs · o primeiro amigo está em %sº no global%n", us, fmt(global.zrevrank(ranked.get(0).getKey())));
        for (int i = 0; i < 3; i++) System.out.printf("    %dº entre os amigos: %s (%s pontos)%n", i + 1, ranked.get(i).getKey(), fmt(ranked.get(i).getValue()));
        System.out.println("  » Com poucos amigos, buscar as pontuações e ordenar na hora é barato. Com milhares, mantém-se um conjunto por grupo.");
    }

    // ---------- helpers ----------

    /** Pontuações com cauda longa (Pareto α = 1,2, mínimo 10): muita gente com pouco, poucos com muito. */
    static long paretoScore(Random rnd) {
        return Math.min(MAX_SCORE, (long) (10 * Math.pow(1 - rnd.nextDouble(), -1 / 1.2)));
    }

    interface Op {
        void run(int k);
    }

    static double timeMicros(int n, Op op, Random rnd) {
        int[] keys = new int[n];
        for (int i = 0; i < n; i++) keys[i] = rnd.nextInt(N);
        for (int i = 0; i < Math.min(n, 2_000); i++) op.run(keys[i]);     // aquece a JIT
        long t0 = System.nanoTime();
        for (int k : keys) op.run(k);
        return (System.nanoTime() - t0) / 1e3 / n;
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String kb(long bytes) {
        return bytes >= 1024 ? String.format("%.1f KB", bytes / 1024.0) : bytes + " B";
    }
}
