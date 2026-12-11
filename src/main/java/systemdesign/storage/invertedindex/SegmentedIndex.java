package systemdesign.storage.invertedindex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Índice em segmentos imutáveis, como o Lucene (e com a mesma lógica da LSM tree do exemplo 18).
 *
 *  - Documentos novos vão para um BUFFER na memória, que ainda não é pesquisável.
 *  - REFRESH: o buffer vira um segmento imutável (um índice invertido pequeno) e passa a aparecer nas buscas.
 *    Por isso o Elasticsearch é "near real-time": um documento aparece no próximo refresh (padrão: 1 s).
 *  - DELETE: um segmento nunca é editado. Apagar marca o doc num bitmap de apagados; ele continua ocupando
 *    espaço e sendo lido nas postings até um MERGE reescrever o segmento sem ele.
 *  - MERGE: quando há {@code mergeFactor} segmentos de tamanho parecido, viram um só (merge por camadas).
 *    Cada busca consulta TODOS os segmentos, então menos segmentos = buscas mais baratas.
 */
public final class SegmentedIndex {

    static final class Segment {
        final InvertedIndex index;
        final int[] globalIds;
        final List<String> texts;
        final BitSet deleted = new BitSet();

        Segment(List<String> texts, int[] globalIds, Analyzer a) {
            this.texts = texts;
            this.globalIds = globalIds;
            this.index = InvertedIndex.build(texts, a);
        }

        int size() {
            return globalIds.length;
        }

        int live() {
            return size() - deleted.cardinality();
        }
    }

    /** Busca de um termo: documentos vivos encontrados e quanto custou. */
    public record SearchResult(int hits, int segmentsVisited, long postingsRead, long deletedSkipped) {
    }

    private final Analyzer analyzer;
    private final int mergeFactor;
    private final int baseSize;
    private final List<Segment> segments = new ArrayList<>();
    private final List<String> buffer = new ArrayList<>();
    private final List<Integer> bufferIds = new ArrayList<>();
    private int nextId;
    long docsWritten, merges;

    /** @param baseSize tamanho típico de um segmento recém-criado (docs por refresh), para calcular as camadas */
    public SegmentedIndex(Analyzer analyzer, int mergeFactor, int baseSize) {
        this.analyzer = analyzer;
        this.mergeFactor = mergeFactor;
        this.baseSize = baseSize;
    }

    public int add(String text) {
        buffer.add(text);
        bufferIds.add(nextId);
        return nextId++;
    }

    public void refresh() {
        if (buffer.isEmpty()) return;
        Segment s = new Segment(new ArrayList<>(buffer), bufferIds.stream().mapToInt(Integer::intValue).toArray(), analyzer);
        docsWritten += s.size();
        segments.add(s);
        buffer.clear();
        bufferIds.clear();
        maybeMerge();
    }

    /** Merge por camadas: junta {@code mergeFactor} segmentos da mesma ordem de grandeza. */
    private void maybeMerge() {
        boolean merged = true;
        while (merged) {
            merged = false;
            for (int tier = 0; tier < 10 && !merged; tier++) {
                List<Segment> same = new ArrayList<>();
                for (Segment s : segments) if (tierOf(s) == tier) same.add(s);
                if (same.size() >= mergeFactor) {
                    mergeSegments(same.subList(0, mergeFactor));
                    merged = true;
                }
            }
        }
    }

    private int tierOf(Segment s) {
        // camada 0: até ~mergeFactor × base; camada 1: até ~mergeFactor² × base; ...
        return (int) Math.floor(Math.log(Math.max(1.0, (double) s.size() / baseSize)) / Math.log(mergeFactor) + 1e-9);
    }

    private void mergeSegments(List<Segment> group) {
        List<String> texts = new ArrayList<>();
        List<Integer> ids = new ArrayList<>();
        for (Segment s : group) {
            for (int i = 0; i < s.size(); i++) {
                if (!s.deleted.get(i)) { texts.add(s.texts.get(i)); ids.add(s.globalIds[i]); }
            }
        }
        segments.removeAll(new ArrayList<>(group));
        Segment m = new Segment(texts, ids.stream().mapToInt(Integer::intValue).toArray(), analyzer);
        docsWritten += m.size();
        merges++;
        segments.add(m);
    }

    /** Junta tudo num segmento só e descarta os apagados (o "force merge" do Elasticsearch). */
    public void forceMerge() {
        if (segments.size() > 1 || segments.stream().anyMatch(s -> !s.deleted.isEmpty())) mergeSegments(new ArrayList<>(segments));
    }

    public boolean delete(int globalId) {
        for (Segment s : segments) {
            for (int i = 0; i < s.size(); i++) {
                if (s.globalIds[i] == globalId) { s.deleted.set(i); return true; }
            }
        }
        int bi = bufferIds.indexOf(globalId);
        if (bi >= 0) { buffer.remove(bi); bufferIds.remove(bi); return true; }
        return false;
    }

    public SearchResult search(String term) {
        String t = analyzer.terms(term).get(0);
        int hits = 0;
        long read = 0, skipped = 0;
        for (Segment s : segments) {
            InvertedIndex.Postings p = s.index.postings(t);
            if (p == null) continue;
            for (int i = 0; i < p.size; i++) {
                read++;
                if (s.deleted.get(p.docs[i])) skipped++;
                else hits++;
            }
        }
        return new SearchResult(hits, segments.size(), read, skipped);
    }

    public int segmentCount() {
        return segments.size();
    }

    public int storedDocs() {
        return segments.stream().mapToInt(Segment::size).sum();
    }

    public int liveDocs() {
        return segments.stream().mapToInt(Segment::live).sum();
    }

    public List<Integer> segmentSizes() {
        return segments.stream().map(Segment::size).toList();
    }
}
