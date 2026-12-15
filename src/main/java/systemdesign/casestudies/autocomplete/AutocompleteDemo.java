package systemdesign.casestudies.autocomplete;

import static systemdesign.common.Console.title;

import systemdesign.caching.lru.LruCache;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo do autocomplete em 8 cenários.
 * Acompanhe a saída junto com docs/casestudies/49-autocomplete.html.
 */
public class AutocompleteDemo {

    static final int LOG_SEARCHES = 5_000_000;
    static final int K = 10;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        QueryLog log = new QueryLog(49);
        long t0 = System.nanoTime();
        long[] counts = log.count(LOG_SEARCHES, 1);
        long countMs = (System.nanoTime() - t0) / 1_000_000;
        t0 = System.nanoTime();
        Trie trie = Trie.build(log.queries, counts, K, id -> true);
        long buildMs = (System.nanoTime() - t0) / 1_000_000;

        scenario1_keystrokes(log, trie);
        List<Session> sessions = sessions(log, trie, 100_000, 7);
        scenario2_estimates(sessions);
        scenario3_structures(log, trie, counts, sessions, countMs, buildMs);
        scenario4_freshness(log, counts);
        scenario5_realtimeCost(log, counts);
        scenario6_prefixCache(sessions);
        scenario7_sharding(sessions);
        scenario8_filter(log, counts, sessions);
    }

    // ---------------------------------------------------------------------------------------

    /** Uma pessoa digitando, tecla a tecla, até a busca que ela quer aparecer entre as 5 sugestões. */
    static void scenario1_keystrokes(QueryLog log, Trie trie) {
        title("Cenário 1 — Tecla a tecla: " + LOG_SEARCHES / 1_000_000 + " milhões de buscas no log, " + fmt(trie.count.length) + " buscas distintas");
        int target = log.indexOf("receita de bolo de cenoura facil");
        String q = log.queries[target];
        System.out.printf("  a pessoa quer \"%s\" (a %dª mais popular, %s buscas no log)%n", q, target + 1, fmt(trie.count[target]));
        List<String> last = null;
        int same = 0;
        for (int i = 1; i <= q.length(); i++) {
            String p = q.substring(0, i);
            Trie.Result r = trie.topK(p, 5);
            List<String> sug = r.ids().stream().map(id -> log.queries[id]).toList();
            boolean found = r.ids().contains(target);
            if (sug.equals(last) && !found) { same++; continue; }
            if (same > 0) System.out.printf("    %-26s   (as mesmas sugestões por mais %d tecla%s)%n", "", same, same > 1 ? "s" : "");
            same = 0;
            last = sug;
            System.out.printf("    %-26s → %s%s%n", "\"" + p + "\"", String.join(" | ", sug), found ? "   ← aparece: 1 clique" : "");
            if (found) {
                System.out.printf("  » %d teclas em vez de %d: a sugestão economizou %d%% da digitação.%n", i, q.length(), Math.round(100.0 * (q.length() - i) / q.length()));
                break;
            }
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Uma sessão de digitação: os intervalos entre teclas e os prefixos digitados. */
    record Session(int target, String[] prefixes, int[] gapAfterMs, int fullLength) {
    }

    /**
     * Gera sessões: a pessoa sorteia uma busca pela popularidade e digita até ela aparecer no top-5.
     * Intervalo entre teclas de 90 a 220 ms; 12% das vezes, uma pausa de 300 a 900 ms (pensando).
     */
    static List<Session> sessions(QueryLog log, Trie trie, int n, long seed) {
        Random rnd = new Random(seed);
        List<Session> out = new ArrayList<>(n);
        for (int s = 0; s < n; s++) {
            int target = log.sample(rnd);
            String q = log.queries[target];
            List<String> pre = new ArrayList<>();
            for (int i = 1; i <= q.length(); i++) {
                String p = q.substring(0, i);
                pre.add(p);
                if (trie.topK(p, 5).ids().contains(target)) break;
            }
            int[] gaps = new int[pre.size()];
            for (int i = 0; i < gaps.length; i++) {
                gaps[i] = rnd.nextDouble() < 0.12 ? 300 + rnd.nextInt(601) : 90 + rnd.nextInt(131);
            }
            gaps[gaps.length - 1] = Integer.MAX_VALUE;           // parou de digitar: olha as sugestões
            out.add(new Session(target, pre.toArray(String[]::new), gaps, q.length()));
        }
        return out;
    }

    /** Prefixos que viram requisição com debounce de {@code d} ms (a requisição só sai depois de d ms sem tecla). */
    static List<String> requests(Session s, int debounceMs) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < s.prefixes().length; i++) {
            if (debounceMs == 0 || s.gapAfterMs()[i] >= debounceMs) out.add(s.prefixes()[i]);
        }
        return out;
    }

    static void scenario2_estimates(List<Session> sessions) {
        title("Cenário 2 — Quantas requisições? (100 mil sessões simuladas; premissa: 1 bilhão de buscas por dia)");
        double typed = sessions.stream().mapToInt(s -> s.prefixes().length).average().orElse(0);
        double full = sessions.stream().mapToInt(Session::fullLength).average().orElse(0);
        System.out.printf("  a busca completa tem %.1f caracteres; a pessoa digita %.1f antes de escolher a sugestão%n", full, typed);
        System.out.printf("  %-26s %16s %14s %14s %18s%n", "", "requisições/busca", "média /s", "pico (2×) /s", "espera extra");
        for (int d : new int[]{0, 100, 150, 300}) {
            double per = sessions.stream().mapToInt(s -> requests(s, d).size()).average().orElse(0);
            double perSec = 1e9 * per / 86_400;
            System.out.printf("  %-26s %16.2f %14s %14s %15d ms%n", d == 0 ? "uma requisição por tecla" : "debounce de " + d + " ms",
                    per, fmt(Math.round(perSec)), fmt(Math.round(2 * perSec)), d);
        }
        System.out.println("  » Sem debounce, cada busca vira uma rajada de requisições, e quase todas são descartadas pela tecla seguinte.");
        System.out.println("  » O debounce corta a maior parte, ao custo de esperar alguns ms antes de mostrar a sugestão.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario3_structures(QueryLog log, Trie trie, long[] counts, List<Session> sessions, long countMs, long buildMs) {
        title("Cenário 3 — Três jeitos de responder (prefixos reais das sessões, debounce de 150 ms)");
        List<String> reqs = new ArrayList<>();
        for (Session s : sessions) reqs.addAll(requests(s, 150));
        List<String> sample = reqs.subList(0, Math.min(20_000, reqs.size()));
        String[] text = log.queries;

        long[] scanWork = new long[sample.size()], subWork = new long[sample.size()], topWork = new long[sample.size()];
        int mismatch = 0;
        for (int i = 0; i < sample.size(); i++) {
            String p = sample.get(i);
            scanWork[i] = text.length;                                  // a varredura olha todas as buscas
            Trie.Result sub = trie.scanSubtree(p, K), top = trie.topK(p, K);
            subWork[i] = sub.work();
            topWork[i] = top.work();
            if (!sub.ids().equals(top.ids())) mismatch++;
        }
        double scanUs = timeUs(sample, p -> linearScan(text, counts, p, K));
        double subUs = timeUs(sample, p -> trie.scanSubtree(p, K));
        double topUs = timeUs(sample, p -> trie.topK(p, K));
        System.out.printf("  %-34s %14s %12s %16s%n", "", "itens olhados", "p99", "tempo médio*");
        System.out.printf("  %-34s %14s %12s %13.1f µs%n", "varrer todas as buscas", fmt(avg(scanWork)), fmt(p99(scanWork)), scanUs);
        System.out.printf("  %-34s %14s %12s %13.1f µs%n", "trie, percorrendo a subárvore", fmt(avg(subWork)), fmt(p99(subWork)), subUs);
        System.out.printf("  %-34s %14s %12s %13.2f µs%n", "trie com top-10 em cada nó", fmt(avg(topWork)), fmt(p99(topWork)), topUs);
        System.out.printf("  as duas tries deram a mesma resposta em %d de %d prefixos (* tempo medido nesta máquina, varia)%n", sample.size() - mismatch, sample.size());
        Trie.Result worst = trie.scanSubtree("c", K);
        System.out.printf("  pior caso, prefixo \"c\": a subárvore tem %s nós; com top-10 pré-calculado, 1 nó%n", fmt(worst.work() - 1));
        long bare = trie.nodes;
        System.out.printf("  memória: %s nós na trie; top-10 em cada nó = %s ids guardados (%.1f por nó)%n", fmt(bare), fmt(trie.topEntries), (double) trie.topEntries / bare);
        System.out.printf("  modelo de bytes (40 B por nó + 8 B por filho + 4 B por id): trie %.0f MB → com top-10 %.0f MB%n",
                (bare * 40 + (bare - 1) * 8) / 1e6, (bare * 40 + (bare - 1) * 8 + trie.topEntries * 4) / 1e6);
        System.out.printf("  construção offline: contar %s buscas em %d ms, montar a trie com os top-10 em %d ms%n", fmt(LOG_SEARCHES), countMs, buildMs);
        System.out.println("  » Pré-calcular troca memória e tempo de construção por uma consulta que só desce |prefixo| nós.");
    }

    static List<Integer> linearScan(String[] text, long[] counts, String p, int k) {
        java.util.PriorityQueue<Integer> heap = new java.util.PriorityQueue<>((a, b) -> Long.compare(counts[a], counts[b]));
        for (int id = 0; id < text.length; id++) {
            if (counts[id] > 0 && text[id].startsWith(p)) {
                heap.add(id);
                if (heap.size() > k) heap.poll();
            }
        }
        return new ArrayList<>(heap);
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Frescor: uma busca nova ("final da copa 2026") explode. Modelo determinístico a partir das taxas:
     * 700 mil buscas por minuto (≈ 1 bilhão por dia); as buscas antigas mantêm a taxa de sempre, com 30 dias
     * de histórico; a nova sobe de 0 a 0,3% de todas as buscas em 60 min e fica lá.
     */
    static void scenario4_freshness(QueryLog log, long[] counts) {
        title("Cenário 4 — Uma busca nova explode: quando ela aparece no top-5?");
        double perMin = 700_000, histMin = 30 * 24 * 60, half = 60;
        String fresh = "final da copa 2026";
        double plateau = 0.003 * perMin;
        String[] prefixes = {"fin", "fi", "f"};
        System.out.printf("  %-44s %10s %10s %10s%n", "", "\"fin\"", "\"fi\"", "\"f\"");
        String[] labels = {"total de 30 dias, snapshot a cada 60 min", "total de 30 dias, tempo real",
                "meia-vida de 1 h, snapshot a cada 10 min", "meia-vida de 1 h, tempo real"};
        for (int strat = 0; strat < 4; strat++) {
            boolean decay = strat >= 2;
            int every = strat == 0 ? 60 : strat == 2 ? 10 : 1;
            StringBuilder row = new StringBuilder(String.format("  %-44s", labels[strat]));
            for (String p : prefixes) {
                // 5º colocado entre as buscas antigas com o prefixo
                double[] rates = Arrays.stream(range(log.size())).filter(id -> log.queries[id].startsWith(p))
                        .mapToDouble(id -> log.share[id] * perMin).sorted().toArray();
                double fifth = rates.length >= 5 ? rates[rates.length - 5] : 0;
                double oldScore = decay ? fifth * half / Math.log(2) : fifth * histMin;
                double freshScore = 0;
                int appears = -1;
                for (int t = 1; t <= 24 * 60 && appears < 0; t++) {
                    double rate = Math.min(1.0, t / 60.0) * plateau;
                    freshScore = decay ? freshScore * Math.pow(0.5, 1 / half) + rate : freshScore + rate;
                    double oldNow = decay ? oldScore : oldScore + fifth * t;
                    if (t % every == 0 && freshScore > oldNow) appears = t;
                }
                row.append(String.format(" %10s", appears < 0 ? "> 24 h" : appears + " min"));
            }
            System.out.println(row);
        }
        System.out.println("  » Com a contagem de 30 dias, a novidade precisa vencer um mês de histórico: em \"f\" ela não entra no mesmo dia.");
        System.out.println("  » Com decaimento, o que conta é o ritmo recente; a reconstrução periódica só soma o atraso do período.");
    }

    static int[] range(int n) {
        int[] r = new int[n];
        for (int i = 0; i < n; i++) r[i] = i;
        return r;
    }

    // ---------------------------------------------------------------------------------------

    /** Quanto custa manter os top-k ao vivo, busca a busca, contra reconstruir. */
    static void scenario5_realtimeCost(QueryLog log, long[] base) {
        title("Cenário 5 — Atualizar ao vivo: cada busca mexe em todos os nós do caminho");
        long[] counts = base.clone();
        Trie trie = Trie.build(log.queries, counts, K, id -> true);
        Random rnd = new Random(5);
        int n = 200_000;
        long path = 0, changed = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            int id = log.sample(rnd);
            path += log.queries[id].length() + 1;
            changed += trie.increment(id, 1);
        }
        double us = (System.nanoTime() - t0) / 1e3 / n;
        System.out.printf("  %s buscas aplicadas uma a uma: %.1f nós no caminho por busca, %.2f listas de top-10 alteradas, %.2f µs por busca*%n",
                fmt(n), (double) path / n, (double) changed / n, us);
        long[] fresh = counts.clone();
        long t1 = System.nanoTime();
        Trie.build(log.queries, fresh, K, id -> true);
        long rebuildMs = (System.nanoTime() - t1) / 1_000_000;
        System.out.printf("  reconstruir a trie inteira: %d ms* (* medido nesta máquina, varia)%n", rebuildMs);
        System.out.printf("  » Cada busca toca uns %.0f nós, mas quase sempre só soma: a lista só muda quando a busca entra ou sobe no top-10.%n", (double) path / n);
        System.out.println("  » Em produção, a escrita ao vivo concorre com milhares de leituras por segundo na mesma árvore; por isso o comum");
        System.out.println("    é reconstruir um snapshot imutável fora do caminho e trocar o ponteiro de uma vez.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario6_prefixCache(List<Session> sessions) {
        title("Cenário 6 — Cache de prefixos (requisições das 100 mil sessões, debounce de 150 ms)");
        List<String> reqs = new ArrayList<>();
        for (Session s : sessions) reqs.addAll(requests(s, 150));
        Map<Integer, Integer> byLen = new HashMap<>();
        java.util.Set<String> distinct = new java.util.HashSet<>(reqs);
        long short2 = reqs.stream().filter(p -> p.length() <= 2).count();
        long distinctShort = distinct.stream().filter(p -> p.length() <= 2).count();
        for (String p : reqs) byLen.merge(Math.min(p.length(), 10), 1, Integer::sum);
        System.out.printf("  %s requisições, %s prefixos distintos; prefixos de até 2 letras: %d distintos, %.1f%% das requisições%n",
                fmt(reqs.size()), fmt(distinct.size()), distinctShort, 100.0 * short2 / reqs.size());
        System.out.printf("  %-18s %12s%n", "itens no cache", "acertos");
        for (int cap : new int[]{100, 1_000, 10_000, 100_000}) {
            LruCache<String, Boolean> cache = new LruCache<>(cap);
            for (String p : reqs) {
                if (cache.get(p) == null) cache.put(p, Boolean.TRUE);
            }
            System.out.printf("  %-18s %11.1f%%%n", fmt(cap), 100 * cache.hitRatio());
        }
        System.out.println("  » Os prefixos curtos são poucos e muito pedidos: um cache pequeno (no servidor, na CDN, até no navegador) resolve boa parte.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario7_sharding(List<Session> sessions) {
        title("Cenário 7 — Dividir em 8 shards (as mesmas requisições)");
        List<String> reqs = new ArrayList<>();
        for (Session s : sessions) reqs.addAll(requests(s, 150));
        int shards = 8;
        // 1) faixas contíguas pela primeira letra (a–c, d–f, ...)
        long[] byLetter = new long[shards];
        for (String p : reqs) byLetter[Math.min(shards - 1, (p.charAt(0) - 'a') * shards / 26)]++;
        // 2) faixas de prefixos de 2 letras equilibradas pela carga medida
        Map<String, Long> two = new java.util.TreeMap<>();
        for (String p : reqs) two.merge(p.length() >= 2 ? p.substring(0, 2) : p, 1L, Long::sum);
        long total = reqs.size(), target = total / shards, acc = 0;
        Map<String, Integer> shardOf = new HashMap<>();
        int cur = 0;
        for (Map.Entry<String, Long> e : two.entrySet()) {
            if (acc + e.getValue() / 2 > target * (cur + 1) && cur < shards - 1) cur++;   // corta perto do alvo
            shardOf.put(e.getKey(), cur);
            acc += e.getValue();
        }
        long[] byRange = new long[shards];
        for (String p : reqs) byRange[shardOf.get(p.length() >= 2 ? p.substring(0, 2) : p)]++;
        // 3) tabela prefixo → top-10, com o shard pelo hash do prefixo inteiro
        long[] byHash = new long[shards];
        for (String p : reqs) byHash[Math.floorMod(p.hashCode() * 0x9E3779B1, shards)]++;
        Map<String, Long> per = new HashMap<>();
        for (String p : reqs) per.merge(p, 1L, Long::sum);
        Map.Entry<String, Long> hottest = per.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
        System.out.printf("  %-46s %14s%n", "", "maior / média");
        System.out.printf("  %-46s %14.2f%n", "trie por faixa da primeira letra (a–c, d–f, …)", maxOverAvg(byLetter));
        System.out.printf("  %-46s %14.2f%n", "trie por faixas de 2 letras, equilibradas", maxOverAvg(byRange));
        System.out.printf("  %-46s %14.2f%n", "tabela prefixo → top-10, shard pelo hash", maxOverAvg(byHash));
        Map.Entry<String, Long> hot2 = two.entrySet().stream().filter(e -> e.getKey().length() == 2).max(Map.Entry.comparingByValue()).orElseThrow();
        System.out.printf("  o prefixo de 2 letras mais pedido, \"%s\", sozinho é %.1f%% das requisições (a média por shard é 12,5%%)%n", hot2.getKey(), 100.0 * hot2.getValue() / total);
        System.out.printf("  o prefixo mais pedido de todos, \"%s\", é %.1f%% das requisições%n", hottest.getKey(), 100.0 * hottest.getValue() / total);
        System.out.printf("  » A primeira letra concentra a carga. Faixas de 2 letras medidas chegam perto do piso de %.2f que o \"%s\" impõe:%n",
                hot2.getValue() * (double) shards / total, hot2.getKey());
        System.out.println("    uma faixa não pode ser menor que o maior prefixo dela, e é preciso medir a carga e redividir quando ela muda.");
        System.out.println("  » Guardar a resposta pronta por prefixo vira chave-valor: o hash espalha quase tão bem, sem medir nada.");
        System.out.println("  » Nada disso divide um prefixo quente: ele precisa de réplicas e de cache.");
    }

    static double maxOverAvg(long[] a) {
        long max = Arrays.stream(a).max().orElse(0);
        double avg = Arrays.stream(a).average().orElse(1);
        return max / avg;
    }

    // ---------------------------------------------------------------------------------------

    static void scenario8_filter(QueryLog log, long[] counts, List<Session> sessions) {
        title("Cenário 8 — Filtrar sugestões proibidas (\"como hackear …\", \"como clonar …\")");
        List<String> reqs = new ArrayList<>();
        for (Session s : sessions) reqs.addAll(requests(s, 150));
        java.util.Set<String> distinct = new java.util.LinkedHashSet<>(reqs);
        long blockedIds = Arrays.stream(range(log.size())).filter(id -> QueryLog.blocked(log.queries[id])).count();
        System.out.printf("  %s das %s buscas distintas são proibidas; %s prefixos distintos pedidos%n", fmt(blockedIds), fmt(log.size()), fmt(distinct.size()));
        long exposed = 0;
        Trie plain = Trie.build(log.queries, counts, K, id -> true);
        for (String p : distinct) for (int id : plain.topK(p, K).ids()) if (QueryLog.blocked(log.queries[id])) { exposed++; break; }
        System.out.printf("  sem filtro: %s prefixos mostrariam pelo menos uma sugestão proibida%n", fmt(exposed));
        System.out.printf("  %-44s %22s%n", "", "prefixos com menos de 10");
        for (int stored : new int[]{10, 15}) {
            Trie t = Trie.build(log.queries, counts, stored, id -> true);
            long shortList = 0;
            for (String p : distinct) {
                Trie.Result r = t.topK(p, stored);
                long ok = r.ids().stream().filter(id -> !QueryLog.blocked(log.queries[id])).count();
                if (ok < Math.min(K, available(t, p))) shortList++;
            }
            System.out.printf("  %-44s %22s%n", "filtrar na consulta, guardando " + stored + " por nó", fmt(shortList));
        }
        Trie clean = Trie.build(log.queries, counts, K, id -> !QueryLog.blocked(log.queries[id]));
        long shortClean = 0;
        for (String p : distinct) if (clean.topK(p, K).ids().size() < Math.min(K, available(clean, p))) shortClean++;
        System.out.printf("  %-44s %22s%n", "filtrar na construção (nem entram na trie)", fmt(shortClean));
        System.out.println("  » Filtrar na consulta deixa a lista curta quando as proibidas ocupavam o top-10; guardar folga ajuda, mas não garante.");
        System.out.println("  » Filtrar na construção resolve, e a lista de bloqueio entra no mesmo pipeline que conta as buscas.");
    }

    /** Quantas buscas permitidas existem embaixo do prefixo (para não cobrar 10 de onde só há 3). */
    static long available(Trie t, String p) {
        long[] steps = {0};
        Trie.Node n = t.find(p, steps);
        if (n == null) return 0;
        long c = 0;
        ArrayList<Trie.Node> stack = new ArrayList<>();
        stack.add(n);
        while (!stack.isEmpty() && c < K) {
            Trie.Node x = stack.remove(stack.size() - 1);
            if (x.terminal >= 0 && !QueryLog.blocked(t.text[x.terminal])) c++;
            for (Trie.Node k : x.kids) stack.add(k);
        }
        return c;
    }

    // ---------- helpers ----------

    static double timeUs(List<String> sample, java.util.function.Consumer<String> f) {
        for (int i = 0; i < Math.min(2_000, sample.size()); i++) f.accept(sample.get(i));    // aquece a JIT
        int n = Math.min(5_000, sample.size());
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) f.accept(sample.get(i));
        return (System.nanoTime() - t0) / 1e3 / n;
    }

    static long avg(long[] a) {
        return Math.round(Arrays.stream(a).average().orElse(0));
    }

    static long p99(long[] a) {
        long[] s = a.clone();
        Arrays.sort(s);
        return s[(int) Math.min(s.length - 1, Math.floor(0.99 * s.length))];
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
