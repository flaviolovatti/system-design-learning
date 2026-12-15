package systemdesign.storage.invertedindex;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Demo do índice invertido e da busca full-text em 8 cenários.
 * Acompanhe a saída junto com docs/storage/39-inverted-index.html.
 */
public class InvertedIndexDemo {

    static final int N = 20_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        List<Corpus.Doc> corpus = Corpus.generate(N, 39);
        scenario1_textToIndex();
        scenario2_scanVsIndex(corpus);
        scenario3_analysis(corpus);
        scenario4_booleanAndPhrase(corpus);
        scenario5_ranking(corpus);
        scenario6_compression(corpus);
        scenario7_segments(corpus);
        scenario8_sharding(corpus);
    }

    /** Quatro documentos pequenos: o caminho do texto até as postings. */
    static void scenario1_textToIndex() {
        title("Cenário 1 — Do texto ao índice (4 documentos)");
        List<String> docs = List.of(
                "O banco de dados guarda os cartões.",
                "Cartão de crédito com taxa de juros alta.",
                "Bancos cobram juros do cartão.",
                "Busca rápida em dados: índices e consultas.");
        Analyzer a = new Analyzer(Analyzer.Options.FULL);
        for (int i = 0; i < docs.size(); i++) {
            String toks = a.analyze(docs.get(i)).stream().map(t -> t.term() + "@" + t.position()).collect(Collectors.joining(" "));
            System.out.printf("  d%d  %-46s → %s%n", i, "\"" + docs.get(i) + "\"", toks);
        }
        InvertedIndex idx = InvertedIndex.build(docs, a);
        System.out.println();
        System.out.println("  dicionário → postings (doc: frequência [posições])");
        for (String t : idx.dictionary().keySet().stream().sorted().toList()) {
            InvertedIndex.Postings p = idx.postings(t);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < p.size; i++) sb.append(String.format("d%d:%d%s ", p.docs[i], p.freqs[i], Arrays.toString(p.positions[i])));
            System.out.printf("    %-10s → %s%n", t, sb.toString().trim());
        }
        System.out.println("  » \"cartões\", \"Cartão\" e \"cartão\" viram o mesmo termo (cartao); \"de\", \"o\", \"os\" somem, mas as posições pulam por eles.");
        System.out.println("  » \"juros\" vira \"juro\" nas duas pontas: a consulta passa pelo mesmo analisador, então casa do mesmo jeito.");
    }

    /** Varrer o texto de todos × ler só as postings do termo. */
    static void scenario2_scanVsIndex(List<Corpus.Doc> corpus) {
        title("Cenário 2 — Varredura × índice (" + fmt(N) + " documentos)");
        Analyzer a = new Analyzer(Analyzer.Options.FULL);
        List<List<String>> tokenized = corpus.stream().map(d -> a.terms(d.text())).toList();
        long totalTokens = tokenized.stream().mapToLong(List::size).sum();
        long t0 = System.nanoTime();
        InvertedIndex idx = InvertedIndex.build(corpus.stream().map(Corpus.Doc::text).toList(), a);
        long buildMs = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("  %s termos (sem contar stopwords) · %s termos distintos no dicionário · índice construído em %d ms%n",
                fmt(totalTokens), fmt(idx.terms()), buildMs);
        System.out.printf("  %-10s %10s %20s %18s %14s %12s%n", "consulta", "docs", "varredura: termos", "índice: postings", "varredura", "índice");
        for (String q : List.of("museu", "ônibus", "juros", "banco")) {
            String term = idx.queryTerms(q).get(0);
            // varredura: olha cada termo de cada documento (repetido 5 vezes para medir tempo com menos ruído)
            int found = 0;
            long scanned = 0, s0 = System.nanoTime();
            for (int rep = 0; rep < 5; rep++) {
                found = 0;
                scanned = 0;
                for (List<String> doc : tokenized) {
                    for (String t : doc) {
                        scanned++;
                        if (t.equals(term)) { found++; break; }
                    }
                }
            }
            double scanUs = (System.nanoTime() - s0) / 5 / 1000.0;
            long i0 = System.nanoTime();
            int[] hits = null;
            for (int rep = 0; rep < 5; rep++) hits = idx.postings(term).docIds();
            double idxUs = (System.nanoTime() - i0) / 5 / 1000.0;
            System.out.printf("  %-10s %10s %20s %18s %11.0f µs %9.1f µs%n", q, fmt(found), fmt(scanned), fmt(hits.length), scanUs, idxUs);
        }
        System.out.println("  » A varredura lê milhões de termos qualquer que seja a consulta (para no 1º acerto de cada doc).");
        System.out.println("  » O índice lê só a lista do termo: o custo é proporcional aos documentos que casam, não ao tamanho do acervo.");
        System.out.println("  (os tempos variam de máquina para máquina; as contagens não)");
    }

    /** Recall e precisão de cada etapa da análise, medidos contra os lemas que o gerador usou. */
    static void scenario3_analysis(List<Corpus.Doc> corpus) {
        title("Cenário 3 — Análise de texto: o que casa com a consulta (verdade = lema usado pelo gerador)");
        Analyzer.Options[] pipes = {
                Analyzer.Options.NONE,
                new Analyzer.Options(true, false, false, false),
                new Analyzer.Options(true, true, false, false),
                new Analyzer.Options(true, true, true, false),
                Analyzer.Options.FULL};
        String[] names = {"texto exato", "+ minúsculas", "+ sem acento", "+ stopwords", "+ stemming"};
        String[][] queries = {{"Cartões", "cartão"}, {"aplicação", "aplicação"}, {"país", "país"}};
        for (String[] q : queries) {
            Set<Integer> truth = new HashSet<>();
            for (Corpus.Doc d : corpus) if (d.lemmas().contains(q[1])) truth.add(d.id());
            System.out.printf("  consulta \"%s\" · %s documentos relevantes (usam \"%s\" em qualquer forma)%n", q[0], fmt(truth.size()), q[1]);
            System.out.printf("    %-14s %-14s %10s %8s %9s%n", "análise", "termo buscado", "casaram", "recall", "precisão");
            for (int i = 0; i < pipes.length; i++) {
                InvertedIndex idx = InvertedIndex.build(corpus.stream().map(Corpus.Doc::text).toList(), new Analyzer(pipes[i]));
                List<String> qt = idx.queryTerms(q[0]);
                int[] hits = idx.or(qt);
                long tp = Arrays.stream(hits).filter(truth::contains).count();
                System.out.printf("    %-14s %-14s %10s %7.1f%% %8.1f%%%n", names[i], String.join(" ", qt), fmt(hits.length),
                        100.0 * tp / truth.size(), hits.length == 0 ? 0 : 100.0 * tp / hits.length);
            }
        }
        System.out.println("  » Minúsculas e acentos trazem quem escreveu \"Cartão\" no início da frase ou \"cartao\" sem acento.");
        System.out.println("  » O stemming junta singular e plural (\"cartões\" → \"cartao\"): o recall sobe.");
        System.out.println("  » Mas cada etapa também junta palavras diferentes: sem acento, \"país\" vira \"pais\", o plural de \"pai\".");
        System.out.println("  » E o stemmer leve erra para os dois lados: \"país\" → \"pai\" (casa com pai), \"países\" → \"pais\" (não casa com país).");
    }

    /** AND, OR e frase, e o custo de interseção com merge × galope. */
    static void scenario4_booleanAndPhrase(List<Corpus.Doc> corpus) {
        title("Cenário 4 — AND, OR e frase");
        InvertedIndex idx = InvertedIndex.build(corpus.stream().map(Corpus.Doc::text).toList(), new Analyzer(Analyzer.Options.FULL));
        System.out.printf("  %-28s %10s%n", "consulta", "docs");
        System.out.printf("  %-28s %10s%n", "banco OR dados", fmt(idx.or(idx.queryTerms("banco dados")).length));
        System.out.printf("  %-28s %10s%n", "banco AND dados", fmt(idx.and(idx.queryTerms("banco dados"), true).docs().length));
        System.out.printf("  %-28s %10s%n", "\"banco de dados\" (frase)", fmt(idx.phrase("banco de dados").length));
        System.out.printf("  %-28s %10s%n", "\"dados de banco\" (frase)", fmt(idx.phrase("dados de banco").length));
        System.out.printf("  %-28s %10s%n", "\"cartão de crédito\" (frase)", fmt(idx.phrase("cartão de crédito").length));
        System.out.println();
        System.out.printf("  %-26s %8s %8s %8s %18s %18s%n", "AND", "df(a)", "df(b)", "result.", "comparações merge", "comparações galope");
        String rare = termWithDf(idx, 20), medium = termWithDf(idx, 300);
        for (String[] pair : new String[][]{{rare, "banco"}, {medium, "banco"}, {"museu", "banco"}, {"juros", "taxa"}, {"banco", "dados"}}) {
            List<String> t = List.of(idx.queryTerms(pair[0]).get(0), idx.queryTerms(pair[1]).get(0));
            InvertedIndex.Match m = idx.and(t, false), g = idx.and(t, true);
            if (m.docs().length != g.docs().length) throw new IllegalStateException("merge e galope discordam");
            System.out.printf("  %-26s %8s %8s %8s %18s %18s%n", pair[0] + " AND " + pair[1], fmt(idx.df(t.get(0))), fmt(idx.df(t.get(1))),
                    fmt(m.docs().length), fmt(m.comparisons()), fmt(g.comparisons()));
        }
        System.out.println("  » AND é interseção de listas ordenadas. Com um termo raro e um comum, galopar na lista longa");
        System.out.println("    custa ~ df(raro) · log(df(comum)/df(raro)), em vez de percorrer as duas.");
        System.out.println("  » Com listas de tamanho parecido, o galope perde para o merge: cada salto e cada busca binária custam comparações.");
        System.out.println("    Motores reais escolhem por par (Lucene usa skip lists e avança a lista longa para o próximo doc da curta).");
        System.out.println("  » A frase usa as posições: \"banco de dados\" exige dados duas posições depois de banco (o \"de\" saiu, mas contou).");
    }

    /** TF-IDF × BM25: o mesmo conjunto de resultados, em ordem diferente. */
    static void scenario5_ranking(List<Corpus.Doc> corpus) {
        title("Cenário 5 — Ranking: TF-IDF × BM25 para \"taxa de juros\"");
        List<String> texts = new ArrayList<>(corpus.stream().map(Corpus.Doc::text).toList());
        String stuffed = "Juros! " + "juros ".repeat(60) + "promoção imperdível clique aqui";
        texts.add(stuffed);                                   // um documento "spam" que repete o termo
        int spamId = texts.size() - 1;
        InvertedIndex idx = InvertedIndex.build(texts, new Analyzer(Analyzer.Options.FULL));
        List<String> q = idx.queryTerms("taxa de juros");
        int[] cand = idx.or(q);
        Scoring.Stats st = Scoring.of(idx);
        List<Scoring.Hit> tfidf = Scoring.top(cand, 5, d -> Scoring.tfidf(st, q, d));
        List<Scoring.Hit> bm25 = Scoring.top(cand, 5, d -> Scoring.bm25(st, q, d));
        System.out.printf("  %s candidatos (OR) · df(taxa)=%s · df(juro)=%s · tamanho médio %.0f termos%n",
                fmt(cand.length), fmt(idx.df("taxa")), fmt(idx.df("juro")), idx.avgLen());
        System.out.printf("  %-4s %-36s %-36s%n", "#", "TF-IDF (tf linear)", "BM25 (k1 = 1,2, b = 0,75)");
        for (int i = 0; i < 5; i++) {
            System.out.printf("  %-4d %-36s %-36s%n", i + 1, describe(idx, tfidf.get(i), spamId), describe(idx, bm25.get(i), spamId));
        }
        int spamRankBm25 = rankOf(Scoring.top(cand, cand.length, d -> Scoring.bm25(st, q, d)), spamId);
        System.out.printf("  posição do doc que repete \"juros\" 61 vezes: TF-IDF #%d · BM25 #%d%n",
                rankOf(Scoring.top(cand, cand.length, d -> Scoring.tfidf(st, q, d)), spamId), spamRankBm25);
        System.out.println("  » No TF-IDF linear, repetir o termo compra a primeira posição. O BM25 satura o tf");
        System.out.println("    (de 1 para 3 ocorrências ganha muito; de 10 para 60, quase nada) e desconta documentos longos.");
    }

    /** Postings comprimidas com delta + varint. */
    static void scenario6_compression(List<Corpus.Doc> corpus) {
        title("Cenário 6 — Compressão das postings: delta + varint");
        InvertedIndex idx = InvertedIndex.build(corpus.stream().map(Corpus.Doc::text).toList(), new Analyzer(Analyzer.Options.FULL));
        long postings = 0, positions = 0, rawDocs = 0, rawFreq = 0, rawPos = 0, cDocs = 0, cFreq = 0, cPos = 0;
        for (InvertedIndex.Postings p : idx.dictionary().values()) {
            postings += p.size;
            rawDocs += 4L * p.size;
            rawFreq += 4L * p.size;
            byte[] enc = PostingsCodec.encode(p.docIds());
            if (!Arrays.equals(PostingsCodec.decode(enc, p.size), p.docIds())) throw new IllegalStateException("codec quebrado");
            cDocs += enc.length;
            cFreq += PostingsCodec.varintBytes(p.freqs, p.size, false);
            for (int i = 0; i < p.size; i++) {
                positions += p.positions[i].length;
                rawPos += 4L * p.positions[i].length;
                cPos += PostingsCodec.varintBytes(p.positions[i], p.positions[i].length, true);
            }
        }
        System.out.printf("  %s postings, %s posições%n", fmt(postings), fmt(positions));
        System.out.printf("  %-12s %14s %16s %8s%n", "", "int de 4 bytes", "delta + varint", "razão");
        System.out.printf("  %-12s %14s %16s %7.1fx%n", "docIds", kb(rawDocs), kb(cDocs), (double) rawDocs / cDocs);
        System.out.printf("  %-12s %14s %16s %7.1fx%n", "frequências", kb(rawFreq), kb(cFreq), (double) rawFreq / cFreq);
        System.out.printf("  %-12s %14s %16s %7.1fx%n", "posições", kb(rawPos), kb(cPos), (double) rawPos / cPos);
        System.out.printf("  %-12s %14s %16s %7.1fx%n", "total", kb(rawDocs + rawFreq + rawPos), kb(cDocs + cFreq + cPos),
                (double) (rawDocs + rawFreq + rawPos) / (cDocs + cFreq + cPos));
        System.out.println();
        System.out.printf("  %-10s %8s %22s%n", "termo", "df", "bytes por docId");
        for (String t : List.of("banco", "juro", termWithDf(idx, 1000), termWithDf(idx, 100), termWithDf(idx, 10))) {
            InvertedIndex.Postings p = idx.postings(t);
            if (p == null) continue;
            System.out.printf("  %-10s %8s %22.2f%n", t, fmt(p.size), (double) PostingsCodec.encode(p.docIds()).length / p.size);
        }
        System.out.println("  » Termo comum = docIds próximos = diferenças pequenas = 1 byte cada. Termo raro salta mais e gasta 2.");
        System.out.println("  » As posições comprimem bem porque, dentro de um documento, também são crescentes e próximas.");
    }

    /** Segmentos imutáveis, refresh, deletes por bitmap e merge. */
    static void scenario7_segments(List<Corpus.Doc> corpus) {
        title("Cenário 7 — Segmentos: refresh a cada 500 docs, merge de 10 em 10");
        SegmentedIndex si = new SegmentedIndex(new Analyzer(Analyzer.Options.FULL), 10, 500);
        System.out.printf("  %10s %10s %-34s %18s%n", "indexados", "segmentos", "tamanhos", "busca \"juros\" lê");
        int[] marks = {1_000, 4_500, 5_000, 12_500, 20_000};
        int mi = 0;
        for (int i = 0; i < corpus.size(); i++) {
            si.add(corpus.get(i).text());
            if ((i + 1) % 500 == 0) si.refresh();
            if (mi < marks.length && i + 1 == marks[mi]) {
                SegmentedIndex.SearchResult r = si.search("juros");
                System.out.printf("  %10s %10d %-34s %12d segm.%n", fmt(i + 1), si.segmentCount(), abbreviate(si.segmentSizes()), r.segmentsVisited());
                mi++;
            }
        }
        System.out.printf("  documentos gravados em segmentos: %s para %s indexados (cada doc foi reescrito %.1f vezes pelos merges)%n",
                fmt(si.docsWritten), fmt(N), (double) si.docsWritten / N);
        int id = si.add("Novidade: zebralândia abriu hoje.");
        System.out.printf("  doc novo antes do refresh: busca \"zebralândia\" acha %d · ", si.search("zebralândia").hits());
        si.refresh();
        System.out.printf("depois do refresh: %d%n", si.search("zebralândia").hits());
        Random rnd = new Random(7);
        int deleted = 0;
        for (int d = 0; d < N; d++) if (rnd.nextDouble() < 0.30 && si.delete(d)) deleted++;
        SegmentedIndex.SearchResult before = si.search("juros");
        System.out.printf("  apaguei %s docs (30%%): guardados %s · vivos %s · busca \"juros\" lê %s postings, %s delas de apagados%n",
                fmt(deleted), fmt(si.storedDocs()), fmt(si.liveDocs()), fmt(before.postingsRead()), fmt(before.deletedSkipped()));
        si.forceMerge();
        SegmentedIndex.SearchResult after = si.search("juros");
        System.out.printf("  depois do force merge: %d segmento · guardados %s · busca lê %s postings, %s de apagados · mesmos %s resultados%n",
                si.segmentCount(), fmt(si.storedDocs()), fmt(after.postingsRead()), fmt(after.deletedSkipped()), fmt(after.hits()));
        System.out.println("  » Mesmo desenho da LSM tree (exemplo 18): escrever é criar arquivo novo; apagar é marcar; o merge limpa.");
    }

    /** Sharding por documento × por termo. */
    static void scenario8_sharding(List<Corpus.Doc> corpus) {
        title("Cenário 8 — Sharding: por documento × por termo");
        Analyzer a = new Analyzer(Analyzer.Options.FULL);
        List<String> texts = corpus.stream().map(Corpus.Doc::text).toList();
        InvertedIndex global = InvertedIndex.build(texts, a);
        List<String> q = global.queryTerms("taxa de juros");
        Scoring.Stats gs = Scoring.of(global);
        List<Scoring.Hit> exactHits = Scoring.top(global.or(q), 10, d -> Scoring.bm25(gs, q, d));
        List<Integer> exact = exactHits.stream().map(Scoring.Hit::doc).toList();

        System.out.println("  por documento: cada shard indexa uma fatia dos docs; a consulta vai a todos e o coordenador junta os top-10");
        System.out.printf("  %8s %10s %26s %26s%n", "shards", "docs/shard", "top-10 igual ao global", "com estatísticas globais");
        for (int shards : new int[]{8, 64, 512}) {
            List<InvertedIndex> parts = new ArrayList<>();
            List<List<Integer>> ids = new ArrayList<>();
            for (int s = 0; s < shards; s++) { parts.add(new InvertedIndex(a)); ids.add(new ArrayList<>()); }
            for (int d = 0; d < texts.size(); d++) { parts.get(d % shards).add(texts.get(d)); ids.get(d % shards).add(d); }
            List<Scoring.Hit> local = new ArrayList<>(), dfs = new ArrayList<>();
            for (int s = 0; s < shards; s++) {
                InvertedIndex p = parts.get(s);
                Scoring.Stats ls = Scoring.of(p);
                Scoring.Stats mixed = new Scoring.Stats() {      // tf e tamanho locais, N e df globais (o "DFS" do Elasticsearch)
                    public int docCount() { return global.docCount(); }
                    public int df(String t) { return global.df(t); }
                    public int tf(String t, int d) { return p.tf(t, d); }
                    public int docLen(int d) { return p.docLen(d); }
                    public double avgLen() { return global.avgLen(); }
                };
                List<Integer> map = ids.get(s);
                for (Scoring.Hit h : Scoring.top(p.or(q), 10, d -> Scoring.bm25(ls, q, d))) local.add(new Scoring.Hit(map.get(h.doc()), h.score()));
                for (Scoring.Hit h : Scoring.top(p.or(q), 10, d -> Scoring.bm25(mixed, q, d))) dfs.add(new Scoring.Hit(map.get(h.doc()), h.score()));
            }
            System.out.printf("  %8d %10s %23d/10 %23d/10%n", shards, fmt(N / shards), overlap(exact, local), overlap(exact, dfs));
        }
        System.out.printf("  no ranking global, o 1º tem %.3f e o 10º tem %.3f: o top-10 inteiro cabe em %.1f%% do placar%n",
                exactHits.get(0).score(), exactHits.get(9).score(), 100 * (exactHits.get(0).score() - exactHits.get(9).score()) / exactHits.get(0).score());
        System.out.println("  » Cada shard calcula o IDF com os SEUS documentos. Com shards pequenos, um termo parece mais raro num shard");
        System.out.println("    do que em outro, e os placares deixam de ser comparáveis. Juntar df globais antes resolve, ao custo de uma ida a mais.");
        System.out.println();
        int shards = 8;
        int sb = Math.floorMod("banco".hashCode(), shards), sd = Math.floorMod("dado".hashCode(), shards);
        long bytesBanco = PostingsCodec.encode(global.postings("banco").docIds()).length, bytesDado = PostingsCodec.encode(global.postings("dado").docIds()).length;
        System.out.println("  por termo: cada shard guarda as postings inteiras de alguns termos (banco → shard " + sb + ", dado → shard " + sd + ")");
        System.out.printf("    \"banco AND dados\": consulta %d shards; a lista menor (%s, %s comprimida) viaja até o outro shard para a interseção%n",
                sb == sd ? 1 : 2, fmt(Math.min(global.df("banco"), global.df("dado"))), kb(Math.min(bytesBanco, bytesDado)));
        System.out.printf("    por documento, a mesma consulta vai a %d shards e cada um devolve só o seu top-10 (~%d bytes)%n", shards, 10 * 12);
        long maxDf = global.dictionary().values().stream().mapToLong(InvertedIndex.Postings::df).max().orElse(0);
        String hot = global.dictionary().entrySet().stream().filter(e -> e.getValue().df() == maxDf).map(java.util.Map.Entry::getKey).findFirst().orElse("?");
        System.out.printf("    e o termo mais comum (\"%s\", em %s de %s docs) concentra a carga num shard só%n", hot, fmt(maxDf), fmt(N));
        System.out.println("  » Quase todo mecanismo de busca usa sharding por documento: escrita local, consultas paralelas, um shard lento");
        System.out.println("    atrasa todas (scatter-gather, exemplo 29). Por termo economiza requisições, mas move listas grandes e cria shards quentes.");
    }

    // ---------- helpers ----------

    /** O termo cujo df é o mais próximo de {@code target} (desempate pela ordem alfabética, para ser determinístico). */
    static String termWithDf(InvertedIndex idx, int target) {
        return idx.dictionary().entrySet().stream()
                .min(java.util.Comparator.<java.util.Map.Entry<String, InvertedIndex.Postings>>comparingInt(e -> Math.abs(e.getValue().df() - target))
                        .thenComparing(java.util.Map.Entry::getKey))
                .orElseThrow().getKey();
    }

    static String describe(InvertedIndex idx, Scoring.Hit h, int spamId) {
        String tag = h.doc() == spamId ? "SPAM" : "d" + h.doc();
        return String.format("%s taxa=%d juro=%d len=%d (%.2f)", tag, idx.tf("taxa", h.doc()), idx.tf("juro", h.doc()), idx.docLen(h.doc()), h.score());
    }

    static int rankOf(List<Scoring.Hit> hits, int doc) {
        for (int i = 0; i < hits.size(); i++) if (hits.get(i).doc() == doc) return i + 1;
        return -1;
    }

    static int overlap(List<Integer> exact, List<Scoring.Hit> merged) {
        List<Integer> top = merged.stream().sorted(java.util.Comparator.comparingDouble(Scoring.Hit::score).reversed().thenComparingInt(Scoring.Hit::doc))
                .limit(10).map(Scoring.Hit::doc).toList();
        int n = 0;
        for (int d : top) if (exact.contains(d)) n++;
        return n;
    }

    static String abbreviate(List<Integer> sizes) {
        String s = sizes.toString();
        return s.length() <= 34 ? s : s.substring(0, 31) + "…]";
    }

    static String kb(long bytes) {
        return bytes >= 1024 * 1024 ? String.format("%.1f MB", bytes / 1048576.0) : String.format("%.1f KB", bytes / 1024.0);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
