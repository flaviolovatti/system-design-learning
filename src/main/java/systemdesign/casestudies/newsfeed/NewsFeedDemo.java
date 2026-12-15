package systemdesign.casestudies.newsfeed;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Estudo de caso: feed de notícias (timeline de uma rede social) em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/33-news-feed.html.
 */
public class NewsFeedDemo {

    static final int USERS = 50_000, POSTS = 100_000, READS = 300_000, PAGE = 20;
    /** Modelo de latência da leitura: buscas em paralelo, em rodadas de até 32, ~1 ms cada; +1 ms para hidratar. */
    static final int PARALLEL = 32;
    /** Vazão dos workers de fan-out: escritas em timelines por segundo. */
    static final int FANOUT_PER_SEC = 10_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        SocialGraph g = SocialGraph.generate(USERS, 0.9, 0.5, 1);
        scenario2_graph(g);
        scenario3_pushPullHybrid(g);
        scenario4_threshold(g);
        scenario5_timelineCap(g);
        scenario6_inactiveUsers(g);
        scenario7_cursorAndDeletes();
    }

    static void scenario1_estimates() {
        title("Cenário 1 — A conta: 200 milhões de usuários ativos por dia");
        long dau = 200_000_000L;
        double opensPerDay = 10, postersShare = 0.10, avgFollowers = 200;
        double reads = dau * opensPerDay, posts = dau * postersShare;
        double pushWrites = posts * avgFollowers;
        System.out.printf("  aberturas do feed: %s/dia → %s/s em média, %s/s no pico (3x)%n", big(reads), fmt(reads / 86_400), fmt(3 * reads / 86_400));
        System.out.printf("  posts: %s/dia (10%% dos usuários publicam 1 por dia) → %s/s%n", big(posts), fmt(posts / 86_400));
        System.out.printf("  leituras por post: %.0f → o feed é dominado pela leitura%n", reads / posts);
        System.out.printf("  push com %.0f seguidores em média: %s de escritas em timelines/dia → %s/s%n", avgFollowers, big(pushWrites), fmt(pushWrites / 86_400));
        long celeb = 100_000_000L;
        System.out.printf("  UM post de uma conta com %s de seguidores = %s de escritas; a 1 milhão/s, %.0f s para chegar a todos%n", big(celeb), big(celeb), celeb / 1_000_000.0);
        double tlBytes = dau * 800 * 8.0;
        System.out.printf("  timelines em cache: 800 ids × 8 bytes × %s de usuários = %.2f TB de memória (só ids, sem conteúdo)%n", big(dau), tlBytes / 1e12);
        System.out.println("  » Ler é 100x mais frequente que publicar: compensa pagar na escrita para a leitura ser barata.");
        System.out.println("  » Mas a escrita não é uniforme: a cauda longa de seguidores transforma um post em 100 milhões de escritas.");
    }

    static void scenario2_graph(SocialGraph g) {
        title("Cenário 2 — A rede simulada: " + fmt(USERS) + " usuários, seguidores com cauda longa");
        int[] c = g.sortedFollowerCounts();
        int n = c.length;
        long top1 = 0;
        for (int i = n - n / 100; i < n; i++) top1 += c[i];
        System.out.printf("  %s relações de \"segue\" · cada usuário segue em média %.0f contas%n", fmt(g.edges()), (double) g.edges() / n);
        System.out.printf("  seguidores: mediana %d · p90 %d · p99 %d · p99,9 %s · maior conta %s (%.0f%% da rede)%n",
                c[n / 2], c[(int) (n * 0.9)], c[(int) (n * 0.99)], fmt(c[(int) (n * 0.999)]), fmt(c[n - 1]), 100.0 * c[n - 1] / n);
        System.out.printf("  o 1%% mais seguido (%d contas) recebe %.0f%% de todas as relações%n", n / 100, 100.0 * top1 / g.edges());
        System.out.println("  » A maioria tem dezenas de seguidores; algumas poucas contas têm metade da rede.");
    }

    static void scenario3_pushPullHybrid(SocialGraph g) {
        title("Cenário 3 — Push × pull × híbrido: " + fmt(POSTS) + " posts e " + fmt(READS) + " aberturas do feed");
        boolean[] allActive = new boolean[USERS];
        Arrays.fill(allActive, true);
        Workload w = Workload.generate(g, POSTS, READS, 3);
        int threshold = 2_000;
        FeedService[] s = {
                new FeedService(FeedService.Strategy.PUSH, g, null, 0, 800, false, allActive),
                new FeedService(FeedService.Strategy.PULL, g, null, 0, 800, false, allActive),
                new FeedService(FeedService.Strategy.HYBRID, g, null, threshold, 800, false, allActive)};
        long mismatches = w.run(g, s);
        System.out.printf("  %-9s %16s %16s %14s %16s %14s %16s%n", "", "escritas em", "maior fan-out", "buscas por", "buscas por", "latência p99", "post da maior");
        System.out.printf("  %-9s %16s %16s %14s %16s %14s %16s%n", "", "timelines", "de um post", "leitura (méd)", "leitura (p99)", "(modelo)", "conta entregue em");
        for (FeedService f : s) {
            int maxFan = f.writesPerPost.max();
            System.out.printf("  %-9s %16s %16s %14.1f %16d %11d ms %16s%n", f.strategy.name().toLowerCase(), fmt(f.timelineWrites), fmt(maxFan),
                    f.fetchesPerRead.mean(), f.fetchesPerRead.percentile(0.99), latencyMs(f.fetchesPerRead.percentile(0.99)),
                    maxFan == 0 ? "na hora" : String.format("%.1f s", (double) maxFan / FANOUT_PER_SEC));
        }
        long celebs = 0;
        for (int u = 0; u < USERS; u++) if (g.followers[u].length >= threshold) celebs++;
        System.out.printf("  híbrido: %d celebridades (>= %s seguidores, %.2f%% das contas) ficam de fora do push%n", celebs, fmt(threshold), 100.0 * celebs / USERS);
        System.out.printf("  os três devolveram o MESMO feed em %s de %s leituras (diferenças: %d)%n", fmt(READS - mismatches), fmt(READS), mismatches);
        System.out.printf("  latência (modelo): %d buscas em paralelo por rodada, ~1 ms cada, +1 ms para hidratar; fan-out a %s escritas/s%n", PARALLEL, fmt(FANOUT_PER_SEC));
        System.out.println("  » Push: leitura de 1 busca, mas um post da maior conta vira dezenas de milhares de escritas.");
        System.out.println("  » Pull: escrita de graça, mas cada leitura consulta cada conta seguida (centenas para quem segue muito).");
        System.out.println("  » Híbrido: corta o pior caso dos dois. As poucas celebridades viram algumas buscas a mais na leitura.");
    }

    static void scenario4_threshold(SocialGraph g) {
        title("Cenário 4 — Onde cortar o híbrido: limiar de seguidores para sair do push");
        boolean[] allActive = new boolean[USERS];
        Arrays.fill(allActive, true);
        Workload w = Workload.generate(g, POSTS, READS, 3);
        int[] thresholds = {200, 500, 1_000, 2_000, 5_000, 10_000, Integer.MAX_VALUE};
        System.out.printf("  %-14s %13s %18s %16s %16s %16s%n", "limiar", "celebridades", "escritas totais", "maior fan-out", "buscas méd.", "buscas p99");
        for (int t : thresholds) {
            FeedService f = new FeedService(FeedService.Strategy.HYBRID, g, null, t, 800, false, allActive);
            w.run(g, new FeedService[]{f});
            long celebs = 0;
            for (int u = 0; u < USERS; u++) if (g.followers[u].length >= t) celebs++;
            System.out.printf("  %-14s %13d %18s %16s %16.1f %16d%n", t == Integer.MAX_VALUE ? "∞ (só push)" : fmt(t), celebs, fmt(f.timelineWrites),
                    fmt(f.writesPerPost.max()), f.fetchesPerRead.mean(), f.fetchesPerRead.percentile(0.99));
        }
        System.out.println("  » Tirar do push só as 42 maiores contas (0,08%) corta 43% das escritas e limita o maior fan-out a ~2 mil.");
        System.out.println("  » Baixar o limiar corta mais escritas e encarece a leitura: com 200, 88% menos escritas e 11 buscas por leitura.");
    }

    static void scenario5_timelineCap(SocialGraph g) {
        title("Cenário 5 — Quantos ids guardar por timeline? (sessões com rolagem: 60% veem 1 página, 20% 2, 10% 3, 10% de 4 a 10)");
        boolean[] allActive = new boolean[USERS];
        Arrays.fill(allActive, true);
        Workload w = Workload.generate(g, POSTS, 0, 5);
        System.out.printf("  %-8s %18s %22s %22s %24s%n", "guarda", "ids em memória", "páginas servidas", "buscas por página", "memória p/ 200 mi de");
        System.out.printf("  %-8s %18s %22s %22s %24s%n", "", "(simulação)", "só pela timeline", "(média)", "usuários (8 bytes/id)");
        for (int cap : new int[]{20, 50, 100, 200, 800}) {
            FeedService f = new FeedService(FeedService.Strategy.HYBRID, g, null, 2_000, cap, false, allActive);
            w.run(g, new FeedService[]{f});
            Random rnd = new Random(55);
            long pages = 0, before = f.fallbacks;
            for (int s = 0; s < 40_000; s++) {
                int user = rnd.nextInt(USERS);
                double x = rnd.nextDouble();
                int depth = x < 0.6 ? 1 : x < 0.8 ? 2 : x < 0.9 ? 3 : 4 + rnd.nextInt(7);
                int cursor = Integer.MAX_VALUE;
                for (int p = 0; p < depth; p++) {
                    int[] page = f.read(user, PAGE, cursor);
                    pages++;
                    if (page.length < PAGE) break;
                    cursor = page[page.length - 1];
                }
            }
            long fb = f.fallbacks - before;
            System.out.printf("  %-8d %18s %21.1f%% %22.1f %21.2f TB%n", cap, fmt(f.timelineEntries()), 100.0 * (pages - fb) / pages,
                    meanLast(f.fetchesPerRead, (int) pages), 200e6 * cap * 8 / 1e12);
        }
        System.out.println("  » Quase ninguém rola fundo. Guardar algumas centenas de ids atende quase todas as páginas;");
        System.out.println("    o resto (rolagem funda, usuário que voltou) cai no pull, mais caro e raro.");
    }

    static void scenario6_inactiveUsers(SocialGraph g) {
        title("Cenário 6 — Não fazer push para quem não abre o app (40% dos usuários ativos)");
        Random rnd = new Random(66);
        boolean[] active = new boolean[USERS];
        for (int u = 0; u < USERS; u++) active[u] = rnd.nextDouble() < 0.4;
        Workload w = Workload.generateWithActivity(g, POSTS, READS, active, 0.03, 6);
        FeedService[] s = {
                new FeedService(FeedService.Strategy.PUSH, g, null, 0, 800, false, active),
                new FeedService(FeedService.Strategy.PUSH, g, null, 0, 800, true, active),
                new FeedService(FeedService.Strategy.HYBRID, g, null, 2_000, 800, true, active)};
        long mismatches = w.run(g, s);
        String[] labels = {"push para todos", "push só para ativos", "híbrido + só ativos"};
        System.out.printf("  %-22s %18s %14s %22s %14s%n", "", "escritas em", "reconstruções", "buscas nas", "buscas por");
        System.out.printf("  %-22s %18s %14s %22s %14s%n", "", "timelines", "(quem voltou)", "reconstruções", "leitura (p99)");
        for (int i = 0; i < s.length; i++) {
            System.out.printf("  %-22s %18s %14s %22s %14d%n", labels[i], fmt(s[i].timelineWrites), fmt(s[i].rebuilds), fmt(s[i].rebuildFetches), s[i].fetchesPerRead.percentile(0.99));
        }
        System.out.printf("  3%% das leituras vêm de quem estava inativo; mesmo feed nas três: %s de %s leituras (diferenças: %d)%n", fmt(READS - mismatches), fmt(READS), mismatches);
        System.out.println("  » 60% dos seguidores não vão ler hoje: gravar nas timelines deles é trabalho jogado fora.");
        System.out.println("  » Quem volta paga uma reconstrução por pull, uma vez, e depois volta a receber push.");
    }

    static void scenario7_cursorAndDeletes() {
        title("Cenário 7 — Paginação por cursor × por offset, e apagar um post");
        List<Integer> feed = new ArrayList<>();
        for (int id = 101; id <= 130; id++) feed.add(0, id);         // mais novo primeiro: 130, 129, ..., 101
        List<Integer> page1 = feed.subList(0, 10);
        System.out.println("  página 1: " + page1);
        List<Integer> afterNews = new ArrayList<>();
        for (int id = 135; id >= 131; id--) afterNews.add(id);
        afterNews.addAll(feed);
        List<Integer> offsetPage2 = afterNews.subList(10, 20);
        int cursor = page1.get(page1.size() - 1);
        List<Integer> cursorPage2 = afterNews.stream().filter(id -> id < cursor).limit(10).toList();
        long dup = offsetPage2.stream().filter(page1::contains).count();
        System.out.println("  chegam 5 posts novos (131 a 135) enquanto o usuário lê a página 1");
        System.out.printf("  página 2 por OFFSET (pula 10): %s → %d repetidos da página 1%n", offsetPage2, dup);
        System.out.printf("  página 2 por CURSOR (id < %d): %s → 0 repetidos, nenhum pulado%n", cursor, cursorPage2);

        SocialGraph tiny = SocialGraph.generate(2_000, 0.9, 0.5, 7);
        Posts posts = new Posts(tiny.users);
        boolean[] all = new boolean[tiny.users];
        Arrays.fill(all, true);
        FeedService f = new FeedService(FeedService.Strategy.PUSH, tiny, posts, 0, 800, false, all);
        int star = 0;
        for (int u = 0; u < tiny.users; u++) if (tiny.followers[u].length > tiny.followers[star].length) star = u;
        int id = posts.publish(star);
        f.onPost(star, id);
        long timelinesWithId = 0, shown = 0;
        posts.delete(id);
        for (int fol : tiny.followers[star]) {
            int[] page = f.read(fol, PAGE, Integer.MAX_VALUE);
            for (int p : page) if (p == id) timelinesWithId++;
            for (int p : page) if (p == id && !posts.isDeleted(p)) shown++;
        }
        System.out.printf("  post apagado da conta com %s seguidores: o id continua em %s timelines; mostrado %d vezes (a hidratação filtra)%n",
                fmt(tiny.followers[star].length), fmt(timelinesWithId), shown);
        System.out.println("  » Cursor = \"me dê os anteriores a este id\": estável mesmo com o feed mudando. Offset desliza junto com as inserções.");
        System.out.println("  » As timelines guardam só ids: apagar ou editar mexe em 1 linha, não em milhares de timelines.");
    }

    // ---------- carga de trabalho ----------

    /** Sequência fixa de posts e leituras, aplicada igual a vários serviços (que compartilham uma tabela de posts). */
    static final class Workload {
        final int[] kind, who;   // kind 0 = post, 1 = leitura

        private Workload(int[] kind, int[] who) {
            this.kind = kind;
            this.who = who;
        }

        static Workload generate(SocialGraph g, int posts, int reads, long seed) {
            boolean[] all = new boolean[g.users];
            Arrays.fill(all, true);
            return generateWithActivity(g, posts, reads, all, 0, seed);
        }

        /** 80% dos posts de usuários ativos ao acaso, 20% do 1% mais seguido (contas de mídia publicam muito). */
        static Workload generateWithActivity(SocialGraph g, int posts, int reads, boolean[] active, double returningShare, long seed) {
            Random rnd = new Random(seed);
            int[] order = new int[g.users];
            for (int i = 0; i < g.users; i++) order[i] = i;
            Integer[] boxed = Arrays.stream(order).boxed().toArray(Integer[]::new);
            Arrays.sort(boxed, (a, b) -> Integer.compare(g.followers[b].length, g.followers[a].length));
            int topN = g.users / 100;
            int[] act = java.util.stream.IntStream.range(0, g.users).filter(u -> active[u]).toArray();
            int[] inact = java.util.stream.IntStream.range(0, g.users).filter(u -> !active[u]).toArray();
            int total = posts + reads;
            int[] kind = new int[total], who = new int[total];
            int p = 0, r = 0;
            for (int i = 0; i < total; i++) {
                boolean isPost = r >= reads || (p < posts && rnd.nextInt(total - i) < posts - p);
                if (isPost) {
                    kind[i] = 0;
                    who[i] = rnd.nextDouble() < 0.2 ? boxed[rnd.nextInt(topN)] : act[rnd.nextInt(act.length)];
                    p++;
                } else {
                    kind[i] = 1;
                    who[i] = inact.length > 0 && rnd.nextDouble() < returningShare ? inact[rnd.nextInt(inact.length)] : act[rnd.nextInt(act.length)];
                    r++;
                }
            }
            return new Workload(kind, who);
        }

        /** Roda nos serviços dados; devolve em quantas leituras os resultados divergiram do primeiro. */
        long run(SocialGraph g, FeedService[] services) {
            Posts posts = new Posts(g.users);
            for (FeedService f : services) f.attach(posts);
            long mismatches = 0;
            for (int i = 0; i < kind.length; i++) {
                if (kind[i] == 0) {
                    int id = posts.publish(who[i]);
                    for (FeedService f : services) f.onPost(who[i], id);
                } else {
                    int[] first = null;
                    boolean diff = false;
                    for (FeedService f : services) {
                        int[] res = f.read(who[i], PAGE, Integer.MAX_VALUE);
                        if (first == null) first = res; else if (!Arrays.equals(first, res)) diff = true;
                    }
                    if (diff) mismatches++;
                }
            }
            return mismatches;
        }
    }

    // ---------- helpers ----------

    static int latencyMs(int fetches) {
        return (fetches + PARALLEL - 1) / PARALLEL + 1;
    }

    static double meanLast(FeedService.IntStats s, int n) {
        int[] v = s.values();
        long sum = 0;
        for (int i = v.length - n; i < v.length; i++) sum += v[i];
        return (double) sum / n;
    }

    static String fmt(double v) {
        return String.format("%,.0f", v);
    }

    static String big(double v) {
        if (v >= 1e9) {
            String s = String.format("%.1f", v / 1e9);
            return (s.endsWith(",0") ? s.substring(0, s.length() - 2) : s) + " bilhões";
        }
        if (v >= 1e6) return String.format("%.0f milhões", v / 1e6);
        return fmt(v);
    }
}
