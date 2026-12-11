package systemdesign.storage.invertedindex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Índice invertido: para cada termo, a lista de documentos onde ele aparece (postings), ordenada por docId,
 * com a frequência do termo em cada documento e as posições (para busca por frase).
 *
 *   "cartao" → [ (doc 3, tf 2, pos [4, 17]), (doc 9, tf 1, pos [0]), ... ]
 *
 * Buscar um termo é um lookup no dicionário e uma leitura da lista: o custo depende de quantos documentos
 * TÊM o termo, não de quantos documentos existem. Em vez de varrer o texto de todos, lê-se só o que interessa.
 */
public final class InvertedIndex {

    /** Postings de um termo (arrays paralelos, ordenados por docId). */
    public static final class Postings {
        int[] docs = new int[4];
        int[] freqs = new int[4];
        int[][] positions = new int[4][];
        int size;

        void add(int doc, int[] pos) {
            if (size == docs.length) {
                docs = Arrays.copyOf(docs, size * 2);
                freqs = Arrays.copyOf(freqs, size * 2);
                positions = Arrays.copyOf(positions, size * 2);
            }
            docs[size] = doc;
            freqs[size] = pos.length;
            positions[size] = pos;
            size++;
        }

        public int df() {
            return size;
        }

        public int[] docIds() {
            return Arrays.copyOf(docs, size);
        }

        int indexOf(int doc) {
            int i = Arrays.binarySearch(docs, 0, size, doc);
            return i >= 0 ? i : -1;
        }
    }

    /** Resultado de uma interseção, com quantas comparações custou. */
    public record Match(int[] docs, long comparisons) {
    }

    final Map<String, Postings> dict = new HashMap<>();
    final Analyzer analyzer;
    int[] docLen = new int[16];
    int docCount;
    long totalLen;

    public InvertedIndex(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    public static InvertedIndex build(List<String> texts, Analyzer analyzer) {
        InvertedIndex idx = new InvertedIndex(analyzer);
        for (String t : texts) idx.add(t);
        return idx;
    }

    /** Indexa o próximo documento (docId = ordem de chegada). */
    public int add(String text) {
        int doc = docCount++;
        List<Analyzer.Token> toks = analyzer.analyze(text);
        Map<String, List<Integer>> pos = new HashMap<>();
        for (Analyzer.Token tk : toks) pos.computeIfAbsent(tk.term(), k -> new ArrayList<>()).add(tk.position());
        for (Map.Entry<String, List<Integer>> e : pos.entrySet()) {
            dict.computeIfAbsent(e.getKey(), k -> new Postings()).add(doc, e.getValue().stream().mapToInt(Integer::intValue).toArray());
        }
        if (doc == docLen.length) docLen = Arrays.copyOf(docLen, doc * 2);
        docLen[doc] = toks.size();
        totalLen += toks.size();
        return doc;
    }

    public Postings postings(String term) {
        return dict.get(term);
    }

    public int docCount() {
        return docCount;
    }

    public int terms() {
        return dict.size();
    }

    public double avgLen() {
        return docCount == 0 ? 0 : (double) totalLen / docCount;
    }

    public int docLen(int doc) {
        return docLen[doc];
    }

    /** Analisa a consulta com o MESMO analisador do índice. */
    public List<String> queryTerms(String q) {
        return analyzer.terms(q);
    }

    // ---------- AND ----------

    /** Interseção por merge: anda nas duas listas ao mesmo tempo. Custa ~ |a| + |b| comparações. */
    public static Match intersectMerge(int[] a, int[] b) {
        int i = 0, j = 0, k = 0;
        long cmp = 0;
        int[] out = new int[Math.min(a.length, b.length)];
        while (i < a.length && j < b.length) {
            cmp++;
            if (a[i] == b[j]) { out[k++] = a[i]; i++; j++; }
            else if (a[i] < b[j]) i++;
            else j++;
        }
        return new Match(Arrays.copyOf(out, k), cmp);
    }

    /**
     * Interseção por galope (exponential search): para cada doc da lista curta, salta na lista longa de 1, 2, 4, 8...
     * até passar dele e faz busca binária no trecho. Custa ~ |curta| · log(|longa| / |curta|): ótimo quando um termo
     * é raro e o outro é comum, o caso típico ("juros" AND "de").
     */
    public static Match intersectGallop(int[] small, int[] big) {
        if (small.length > big.length) { int[] t = small; small = big; big = t; }
        long cmp = 0;
        int[] out = new int[small.length];
        int k = 0, lo = 0, n = big.length;
        for (int x : small) {
            if (lo >= n) break;
            int bound = 1;
            while (lo + bound < n && big[lo + bound] < x) { cmp++; bound <<= 1; }   // galopa: 1, 2, 4, 8...
            int l = lo + (bound >> 1), r = Math.min(lo + bound, n - 1);
            while (l <= r) {                                                         // busca binária no trecho
                cmp++;
                int m = (l + r) >>> 1;
                if (big[m] < x) l = m + 1; else r = m - 1;
            }
            lo = l;
            if (lo < n) {
                cmp++;
                if (big[lo] == x) { out[k++] = x; lo++; }
            }
        }
        return new Match(Arrays.copyOf(out, k), cmp);
    }

    /** AND de vários termos: começa pelo mais raro (lista menor), e cada interseção só encolhe o resultado. */
    public Match and(List<String> terms, boolean gallop) {
        List<Postings> ps = new ArrayList<>();
        for (String t : terms) {
            Postings p = dict.get(t);
            if (p == null) return new Match(new int[0], 0);
            ps.add(p);
        }
        ps.sort(Comparator.comparingInt(Postings::df));
        int[] acc = ps.get(0).docIds();
        long cmp = 0;
        for (int i = 1; i < ps.size(); i++) {
            Match m = gallop ? intersectGallop(acc, ps.get(i).docIds()) : intersectMerge(acc, ps.get(i).docIds());
            acc = m.docs();
            cmp += m.comparisons();
        }
        return new Match(acc, cmp);
    }

    /** OR: união das listas (aqui, por merge simples). */
    public int[] or(List<String> terms) {
        java.util.TreeSet<Integer> set = new java.util.TreeSet<>();
        for (String t : terms) {
            Postings p = dict.get(t);
            if (p != null) for (int i = 0; i < p.size; i++) set.add(p.docs[i]);
        }
        return set.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Frase: os termos têm de aparecer em posições consecutivas, respeitando as lacunas das stopwords
     * ("banco de dados" → banco na posição p e dados em p + 2). Primeiro um AND, depois a checagem das posições.
     */
    public int[] phrase(String q) {
        List<Analyzer.Token> qt = analyzer.analyze(q);
        if (qt.isEmpty()) return new int[0];
        int[] cand = and(qt.stream().map(Analyzer.Token::term).toList(), true).docs();
        List<Integer> out = new ArrayList<>();
        int base = qt.get(0).position();
        for (int doc : cand) {
            Postings first = dict.get(qt.get(0).term());
            int[] starts = first.positions[first.indexOf(doc)];
            for (int s : starts) {
                boolean ok = true;
                for (int k = 1; k < qt.size() && ok; k++) {
                    Postings p = dict.get(qt.get(k).term());
                    int want = s + (qt.get(k).position() - base);
                    ok = Arrays.binarySearch(p.positions[p.indexOf(doc)], want) >= 0;
                }
                if (ok) { out.add(doc); break; }
            }
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    public int tf(String term, int doc) {
        Postings p = dict.get(term);
        if (p == null) return 0;
        int i = p.indexOf(doc);
        return i < 0 ? 0 : p.freqs[i];
    }

    public int df(String term) {
        Postings p = dict.get(term);
        return p == null ? 0 : p.size;
    }

    public Map<String, Postings> dictionary() {
        return dict;
    }
}
