package systemdesign.casestudies.searchengine;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Exemplo 97 — motor de busca de ponta a ponta.
 *
 * <p>Cinco cenários sobre a mesma web sintética (semente 97): ingestão (dedup e segmentos), ranking em
 * duas fases, índice distribuído com scatter-gather, cache de resultados com frescor e avaliação por
 * cliques e teste A/B. Tudo é contado (páginas, postings, consultas) ou vem de um modelo de latência declarado,
 * para a saída ser sempre a mesma.
 */
public final class SearchEngineDemo {

    static final long SEED = 97;
    static final int JUDGED = 100;     // as 100 consultas mais populares têm julgamento

    public static void main(String[] args) {
        Corpus c = new Corpus(SEED);
        Ranking rk = new Ranking(c, SEED + 1);
        boolean[] canon = ingestion(c, rk);
        Index idx = new Index(c, canon);
        twoPhase(c, rk, idx, canon);
        cluster(rk, idx);
        cache(c, rk, idx, canon);
        clicks(rk, idx, canon);
    }

    // ------------------------------------------------------------------ 1
    static boolean[] ingestion(Corpus c, Ranking rk) {
        title("1. Ingestão: cópias e segmentos antes de qualquer consulta");
        System.out.printf("Crawler trouxe %d páginas: %d originais, %d cópias exatas, %d quase-cópias (2%% das palavras trocadas).%n",
                c.n, Corpus.ORIGINALS, Corpus.EXACT_COPIES, Corpus.NEAR_COPIES);
        long[] eh = new long[c.n], sh = new long[c.n];
        for (int d = 0; d < c.n; d++) { eh[d] = Index.exactHash(c.tokens[d]); sh[d] = Index.simhash(c.tokens[d]); }
        int copies = Corpus.EXACT_COPIES + Corpus.NEAR_COPIES;

        System.out.println();
        System.out.println("dedup                    cópias pegas   originais descartados   páginas indexadas");
        boolean[] none = new boolean[c.n];
        Arrays.fill(none, true);
        boolean[] exact = new boolean[c.n];
        Map<Long, Integer> seen = new HashMap<>();
        for (int d = 0; d < c.n; d++) exact[d] = seen.putIfAbsent(eh[d], d) == null;
        printDedup("nenhum", c, none, copies);
        printDedup("hash exato", c, exact, copies);
        boolean[] chosen = null;
        for (int k : new int[] {3, 6, 10, 16}) {
            boolean[] keep = new boolean[c.n];
            int[] kept = new int[c.n]; int nk = 0;
            for (int d = 0; d < c.n; d++) {
                boolean dup = false;
                for (int i = 0; i < nk && !dup; i++) dup = Long.bitCount(sh[d] ^ sh[kept[i]]) <= k;
                keep[d] = !dup;
                if (!dup) kept[nk++] = d;
            }
            printDedup("SimHash, distância ≤ " + k, c, keep, copies);
            if (k == 10) chosen = keep;
        }

        System.out.println();
        System.out.println("Top-10 do BM25 nas 100 consultas mais populares:");
        for (int pass = 0; pass < 2; pass++) {
            boolean[] inc = pass == 0 ? none : chosen;
            Index ix = new Index(c, inc);
            int slots = 0, copySlots = 0, repeatedQ = 0;
            for (int qi = 0; qi < JUDGED; qi++) {
                int[] top = ix.search(rk.q[qi], c.n).top(10);
                int[] root = new int[top.length];
                boolean rep = false;
                for (int i = 0; i < top.length; i++) {
                    root[i] = c.copyOf[top[i]] < 0 ? top[i] : c.copyOf[top[i]];
                    if (c.copyOf[top[i]] >= 0) copySlots++;
                    for (int j = 0; j < i; j++) if (root[j] == root[i]) rep = true;
                }
                slots += top.length;
                if (rep) repeatedQ++;
            }
            System.out.printf(Locale.ROOT, "  %-28s %5.1f%% das posições são cópias; %d de %d consultas mostram o mesmo texto duas vezes; %,d postings%n",
                    pass == 0 ? "sem dedup:" : "SimHash ≤ 10:", 100.0 * copySlots / slots, repeatedQ, JUDGED, ix.postings());
        }

        int docs = count(chosen);
        System.out.println();
        System.out.printf("Indexação de %d páginas a 20 páginas/s (200 s); política em camadas junta 10 segmentos do mesmo tamanho:%n", docs);
        System.out.println("refresh    merge   segmentos criados   vivos (média)   vivos no fim   escrita total   espera até aparecer");
        for (int r : new int[] {1, 10, 60}) {
            for (boolean merge : new boolean[] {false, true}) {
                if (!merge && r != 1) continue;
                long[] s = segments(docs, 20, r, merge);
                System.out.printf(Locale.ROOT, "%4d s     %-5s   %17d   %13.1f   %12d   %12.2fx   %15.1f s%n",
                        r, merge ? "sim" : "não", s[0], s[1] / 10.0, s[2], (docs + s[3]) / (double) docs, r / 2.0);
            }
        }
        return chosen;
    }

    static void printDedup(String name, Corpus c, boolean[] keep, int copies) {
        int caught = 0, lost = 0;
        for (int d = 0; d < c.n; d++) {
            if (keep[d]) continue;
            if (c.copyOf[d] >= 0) caught++; else lost++;
        }
        System.out.printf("%-24s %6d/%d %18d %19d%n", name, caught, copies, lost, count(keep));
    }

    /** {criados, média de vivos ×10, vivos no fim, páginas reescritas por merge}. */
    static long[] segments(int docs, int rate, int refresh, boolean merge) {
        List<Integer> seg = new ArrayList<>();
        long created = 0, rewritten = 0, liveSum = 0; int samples = 0, pending = 0, indexed = 0;
        int seconds = (docs + rate - 1) / rate;
        for (int t = 1; t <= seconds; t++) {
            int add = Math.min(rate, docs - indexed);
            pending += add; indexed += add;
            if ((t % refresh == 0 || t == seconds) && pending > 0) {
                seg.add(pending); pending = 0; created++;
                while (merge) {
                    int tier = -1;
                    int[] perTier = new int[8];
                    for (int s : seg) perTier[(int) Math.log10(s)]++;
                    for (int k = 0; k < 8; k++) if (perTier[k] >= 10) { tier = k; break; }
                    if (tier < 0) break;
                    int sum = 0, taken = 0;
                    for (Iterator<Integer> it = seg.iterator(); it.hasNext() && taken < 10; ) {
                        int s = it.next();
                        if ((int) Math.log10(s) == tier) { sum += s; taken++; it.remove(); }
                    }
                    seg.add(sum); rewritten += sum;
                }
            }
            liveSum += seg.size(); samples++;
        }
        return new long[] {created, Math.round(10.0 * liveSum / samples), seg.size(), rewritten};
    }

    // ------------------------------------------------------------------ 2
    static void twoPhase(Corpus c, Ranking rk, Index idx, boolean[] canon) {
        title("2. Ranking em duas fases: BM25 barato, ranker caro só no topo");
        System.out.printf("%d consultas julgadas (as mais populares); índice com %d páginas. Ranker caro: 0,02 ms por página (premissa).%n",
                JUDGED, idx.nDocs);
        Index.Hits[] hits = new Index.Hits[JUDGED];
        double matched = 0;
        for (int qi = 0; qi < JUDGED; qi++) { hits[qi] = idx.search(rk.q[qi], c.n); matched += hits[qi].docs().length; }
        System.out.printf(Locale.ROOT, "Cada consulta casa com %.1f páginas em média.%n%n", matched / JUDGED);
        System.out.println("estratégia                 NDCG@10   spam no top-10   outro tópico   páginas no ranker   custo do ranker");
        int[] ks = {0, 10, 30, 100, 300, Integer.MAX_VALUE};
        for (int k : ks) {
            double nd = 0, ranked = 0; int spam = 0, off = 0, slots = 0;
            for (int qi = 0; qi < JUDGED; qi++) {
                int[] top = k == 0 ? hits[qi].top(10) : rk.rerank(qi, hits[qi], k);
                if (k > 0) ranked += Math.min(k, hits[qi].docs().length);
                nd += rk.ndcg(qi, top, canon);
                for (int d : top) { slots++; if (c.spam[d]) spam++; else if (c.topic[d] != rk.qTopic[qi]) off++; }
            }
            String name = k == 0 ? "só BM25" : k == Integer.MAX_VALUE ? "ranker em tudo que casa" : "BM25 top-" + k + " → ranker";
            System.out.printf(Locale.ROOT, "%-26s %7.3f %15.1f%% %13.1f%% %19.1f %15.2f ms%n",
                    name, nd / JUDGED, 100.0 * spam / slots, 100.0 * off / slots, ranked / JUDGED, ranked / JUDGED * 0.02);
        }
    }

    // ------------------------------------------------------------------ 3
    static void cluster(Ranking rk, Index idx) {
        title("3. Índice distribuído: scatter-gather e a cauda");
        System.out.println("10.000 consultas pela popularidade. Modelo de cada shard (premissa): (0,5 ms + 0,05 ms por posting lido)");
        System.out.println("× ruído lognormal (σ = 0,3); 1% das respostas pega uma pausa de 30–60 ms (GC, compactação). Agregador: 0,05 ms por shard.");
        int nq = 10_000;
        int[] seq = new int[nq];
        Random qr = new Random(SEED + 3);
        for (int i = 0; i < nq; i++) seq[i] = rk.sampleQuery(qr);
        Index.Hits[] memo = new Index.Hits[Ranking.QUERIES];

        System.out.println();
        System.out.println("partição por documento        p50        p99     p99,9   parciais   top-10 igual ao completo   pedidos extras");
        for (int s : new int[] {1, 4, 16, 64}) printLatency("" + s + (s == 1 ? " nó (índice inteiro)" : " shards, espera todos"), rk, idx, seq, memo, s, 0, 0);
        printLatency("16 shards + hedge após 8 ms", rk, idx, seq, memo, 16, 8, 0);
        printLatency("16 shards + prazo de 10 ms", rk, idx, seq, memo, 16, 0, 10);
        printLatency("16 + hedge 8 ms + prazo 10 ms", rk, idx, seq, memo, 16, 8, 10);

        // partição por termo × por documento, 16 shards
        int S = 16;
        double contacted = 0, shippedTerm = 0;
        long[] workDoc = new long[S], workTerm = new long[S];
        for (int qi : seq) {
            boolean[] hit = new boolean[S];
            for (int t : rk.q[qi]) {
                int sh = (int) Long.remainderUnsigned(Index.mix(t), S);
                hit[sh] = true;
                int p = idx.postDoc[t].length;
                workTerm[sh] += p; shippedTerm += p;
                for (int d : idx.postDoc[t]) workDoc[d % S]++;
            }
            for (boolean b : hit) if (b) contacted++;
        }
        long total = Arrays.stream(workDoc).sum();
        System.out.println();
        System.out.println("16 shards                  shards por consulta   itens pela rede por consulta   shard mais carregado");
        System.out.printf(Locale.ROOT, "por documento %31d %30s %19.1f%%%n", S, "até 160 (top-10 de cada)", 100.0 * Arrays.stream(workDoc).max().getAsLong() / total);
        System.out.printf(Locale.ROOT, "por termo %35.2f %22.1f postings %19.1f%%%n", contacted / nq, shippedTerm / nq, 100.0 * Arrays.stream(workTerm).max().getAsLong() / total);
        System.out.println("(com carga perfeitamente igual, cada shard faria 6,3% do trabalho)");
    }

    static void printLatency(String name, Ranking rk, Index idx, int[] seq, Index.Hits[] memo, int S, double hedge, double deadline) {
        Random r = new Random(SEED + 30);
        double[] lat = new double[seq.length];
        int partial = 0; long extra = 0; double overlap = 0;
        for (int i = 0; i < seq.length; i++) {
            int qi = seq[i];
            int[] per = new int[S];
            for (int t : rk.q[qi]) for (int d : idx.postDoc[t]) per[d % S]++;
            double worst = 0;
            boolean[] late = new boolean[S];
            for (int s = 0; s < S; s++) {
                double l = shardLatency(per[s], r);
                if (hedge > 0 && l > hedge) { extra++; l = Math.min(l, hedge + shardLatency(per[s], r)); }
                if (deadline > 0 && l > deadline) { late[s] = true; l = deadline; }
                worst = Math.max(worst, l);
            }
            lat[i] = worst + 0.05 * S;
            boolean anyLate = false;
            for (boolean b : late) anyLate |= b;
            if (!anyLate) { overlap += 1; continue; }
            partial++;
            if (memo[qi] == null) memo[qi] = idx.search(rk.q[qi], Integer.MAX_VALUE);
            int[] full = memo[qi].top(10);
            int same = 0, got = 0;
            int[] mine = new int[10];
            for (int d : memo[qi].docs()) { if (got == 10) break; if (!late[d % S]) mine[got++] = d; }
            for (int a : full) for (int j = 0; j < got; j++) if (mine[j] == a) same++;
            overlap += full.length == 0 ? 1 : same / (double) full.length;
        }
        Arrays.sort(lat);
        System.out.printf(Locale.ROOT, "%-29s %7.2f ms %7.2f ms %7.2f ms %8.2f%% %23.2f%% %14.2f%%%n", name,
                lat[lat.length / 2], lat[(int) (lat.length * 0.99)], lat[(int) (lat.length * 0.999)],
                100.0 * partial / seq.length, 100.0 * overlap / seq.length, 100.0 * extra / ((double) seq.length * S));
    }

    static double shardLatency(int postings, Random r) {
        double l = (0.5 + 0.05 * postings) * Math.exp(0.3 * r.nextGaussian());
        if (r.nextDouble() < 0.01) l += 30 + 30 * r.nextDouble();
        return l;
    }

    // ------------------------------------------------------------------ 4
    static void cache(Corpus c, Ranking rk, Index idx, boolean[] canon) {
        title("4. Cache de resultados × frescor");
        System.out.println("200 s de tráfego a 100 consultas/s (20.000), popularidade Zipf entre 2.000 consultas. O índice começa com as");
        System.out.println("páginas de id < 3.000 e recebe 5 páginas novas por segundo, visíveis a cada refresh de 1 s. Cache LRU de 500 entradas.");
        System.out.println("\"Velha\" = o cache devolveu um top-10 diferente do que o índice daria naquele instante.");
        int nq = 20_000, qps = 100, cap = 500;
        int[] seq = new int[nq];
        Random qr = new Random(SEED + 4);
        for (int i = 0; i < nq; i++) seq[i] = rk.sampleQuery(qr);
        Map<Long, int[]> memo = new HashMap<>();
        System.out.println();
        System.out.println("política                          acertos   respostas velhas   buscas no índice   invalidações à toa");
        String[] names = {"sem invalidação", "TTL 60 s", "TTL 10 s", "esvazia a cada refresh", "invalida por termo das páginas novas"};
        for (int p = 0; p < names.length; p++) {
            LinkedHashMap<Integer, long[]> lru = new LinkedHashMap<>(16, 0.75f, true);  // valor: {versão, instante}
            Map<Integer, int[]> stored = new HashMap<>();
            int hits = 0, stale = 0, searches = 0, useless = 0, version = 0;
            for (int i = 0; i < nq; i++) {
                int now = i / qps;                       // segundos
                while (version < now) {                  // refresh: 5 páginas novas
                    int from = visible(version), to = visible(version + 1);
                    version++;
                    if (p == 3) { lru.clear(); stored.clear(); }
                    if (p == 4) {
                        boolean[] term = new boolean[Corpus.TERM_SPACE];
                        for (int d = from; d < to; d++) if (canon[d]) for (int t : c.tokens[d]) term[t] = true;
                        for (Iterator<Map.Entry<Integer, long[]>> it = lru.entrySet().iterator(); it.hasNext(); ) {
                            Map.Entry<Integer, long[]> e = it.next();
                            boolean hitTerm = false;
                            for (int t : rk.q[e.getKey()]) hitTerm |= term[t];
                            if (!hitTerm) continue;
                            if (Arrays.equals(stored.get(e.getKey()), current(rk, idx, memo, e.getKey(), version))) useless++;
                            stored.remove(e.getKey()); it.remove();
                        }
                    }
                }
                int qi = seq[i];
                int[] cur = current(rk, idx, memo, qi, version);
                long[] meta = lru.get(qi);
                int ttl = p == 1 ? 60 : p == 2 ? 10 : Integer.MAX_VALUE;
                if (meta != null && now - meta[1] < ttl) {
                    hits++;
                    if (!Arrays.equals(stored.get(qi), cur)) stale++;
                } else {
                    searches++;
                    lru.put(qi, new long[] {version, now});
                    stored.put(qi, cur);
                    if (lru.size() > cap) {
                        Integer old = lru.keySet().iterator().next();
                        lru.remove(old); stored.remove(old);
                    }
                }
            }
            System.out.printf(Locale.ROOT, "%-37s %5.1f%% %17.2f%% %18d %20s%n", names[p], 100.0 * hits / nq, 100.0 * stale / nq,
                    searches, p == 4 ? String.valueOf(useless) : "—");
        }
    }

    static int visible(int version) { return 3000 + 5 * version; }

    static int[] current(Ranking rk, Index idx, Map<Long, int[]> memo, int qi, int version) {
        return memo.computeIfAbsent((long) qi * 1000 + version, k -> idx.search(rk.q[qi], visible(version)).top(10));
    }

    // ------------------------------------------------------------------ 5
    static final double[] EXAM = {0.95, 0.75, 0.60, 0.50, 0.42, 0.36, 0.31, 0.27, 0.24, 0.22};
    static final double[] ATTRACT = {0.05, 0.30, 0.55, 0.80};

    static void clicks(Ranking rk, Index idx, boolean[] canon) {
        title("5. Avaliação: julgamentos, cliques e teste A/B");
        System.out.println("Modelo de clique por posição (premissa): o usuário olha a posição i com probabilidade 0,95 … 0,22 e clica no");
        System.out.println("que olhou com probabilidade 5%, 30%, 55% ou 80% conforme a nota 0–3. A = BM25 top-30 → ranker; B = BM25 top-100 → ranker.");
        int[][] A = new int[JUDGED][], Bk = new int[JUDGED][];
        double ndA = 0, ndB = 0;
        for (int qi = 0; qi < JUDGED; qi++) {
            Index.Hits h = idx.search(rk.q[qi], Integer.MAX_VALUE);
            A[qi] = rk.rerank(qi, h, 30); Bk[qi] = rk.rerank(qi, h, 100);
            ndA += rk.ndcg(qi, A[qi], canon); ndB += rk.ndcg(qi, Bk[qi], canon);
        }
        System.out.printf(Locale.ROOT, "NDCG@10 pelos julgamentos: A %.3f, B %.3f.%n", ndA / JUDGED, ndB / JUDGED);
        double[] judgedCdf = Corpus.cdf(JUDGED, 1.0);

        // a) viés de posição nos logs de A
        Random r = new Random(SEED + 5);
        long[][] imp = new long[10][4], clk = new long[10][4];
        for (int s = 0; s < 50_000; s++) {
            int qi = Corpus.sample(judgedCdf, r);
            for (int i = 0; i < A[qi].length; i++) {
                int g = rk.grade(qi, A[qi][i]);
                imp[i][g]++;
                if (r.nextDouble() < EXAM[i] && r.nextDouble() < ATTRACT[g]) clk[i][g]++;
            }
        }
        System.out.println();
        System.out.println("50.000 sessões com A — taxa de clique por posição e nota:");
        System.out.println("posição   nota 0    nota 1    nota 2    nota 3");
        for (int i : new int[] {0, 1, 2, 4, 7, 9}) {
            StringBuilder sb = new StringBuilder(String.format("%4d   ", i + 1));
            for (int g = 0; g < 4; g++) sb.append(imp[i][g] < 200 ? "       — " : String.format(Locale.ROOT, "%8.1f%% ", 100.0 * clk[i][g] / imp[i][g]));
            System.out.println(sb.toString().stripTrailing());
        }
        System.out.println("Corrigindo pela chance de ser visto (cliques ÷ probabilidade de olhar a posição):");
        StringBuilder ips = new StringBuilder("  ");
        for (int g = 0; g < 4; g++) {
            double c = 0, n = 0;
            for (int i = 0; i < 10; i++) { c += clk[i][g] / EXAM[i]; n += imp[i][g]; }
            ips.append(String.format(Locale.ROOT, "nota %d → %.1f%%   ", g, 100.0 * c / n));
        }
        System.out.println(ips.toString().stripTrailing());

        // b) teste A/B: quantas sessões para enxergar uma diferença de NDCG de 0,055
        System.out.println();
        System.out.println("Teste A/B (metade das sessões vê A, metade vê B; vence quem tiver mais cliques por sessão), 300 repetições:");
        System.out.println("sessões    aponta B   empata ou aponta A");
        for (int n : new int[] {300, 1000, 3000, 10000}) {
            int abOk = 0;
            for (int trial = 0; trial < 300; trial++) {
                Random tr = new Random(SEED * 1_000_003L + n * 1000L + trial);
                long ca = 0, cb = 0;
                for (int s = 0; s < n; s++) {
                    int qi = Corpus.sample(judgedCdf, tr);
                    long k = simulate(rk, qi, s % 2 == 0 ? A[qi] : Bk[qi], tr);
                    if (s % 2 == 0) ca += k; else cb += k;
                }
                if (cb > ca) abOk++;
            }
            System.out.printf(Locale.ROOT, "%6d %10.1f%% %19.1f%%%n", n, 100.0 * abOk / 300, 100.0 * (300 - abOk) / 300);
        }
    }

    static long simulate(Ranking rk, int qi, int[] list, Random r) {
        long k = 0;
        for (int i = 0; i < list.length; i++) if (r.nextDouble() < EXAM[i] && r.nextDouble() < ATTRACT[rk.grade(qi, list[i])]) k++;
        return k;
    }

    static int count(boolean[] b) { int n = 0; for (boolean x : b) if (x) n++; return n; }

    private SearchEngineDemo() { }
}
