package systemdesign.storage.invertedindex;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.IntToDoubleFunction;

/**
 * Ranking: dos documentos que casam, quais mostrar primeiro.
 *
 *  - TF-IDF clássico: soma, por termo, tf · ln(N / df). Um termo raro (df pequeno) vale mais que um comum.
 *    O tf é linear: um documento que repete "juros" 60 vezes ganha 60 vezes mais, e documentos longos
 *    ganham só por terem mais palavras.
 *  - BM25 (Lucene, Elasticsearch, OpenSearch, padrão desde o Lucene 6): o tf SATURA (a 10ª repetição vale
 *    pouco mais que a 3ª), controlado por k1 = 1,2, e é normalizado pelo tamanho do documento, por b = 0,75.
 */
public final class Scoring {

    public record Hit(int doc, double score) {
    }

    /** Estatísticas que o ranking precisa: N, df de cada termo, tf, tamanho do doc e tamanho médio. */
    public interface Stats {
        int docCount();

        int df(String term);

        int tf(String term, int doc);

        int docLen(int doc);

        double avgLen();
    }

    static final double K1 = 1.2, B = 0.75;

    private Scoring() {
    }

    public static Stats of(InvertedIndex idx) {
        return new Stats() {
            public int docCount() { return idx.docCount(); }
            public int df(String t) { return idx.df(t); }
            public int tf(String t, int d) { return idx.tf(t, d); }
            public int docLen(int d) { return idx.docLen(d); }
            public double avgLen() { return idx.avgLen(); }
        };
    }

    public static double tfidf(Stats s, List<String> terms, int doc) {
        double score = 0;
        for (String t : terms) {
            int tf = s.tf(t, doc), df = s.df(t);
            if (tf > 0 && df > 0) score += tf * Math.log((double) s.docCount() / df);
        }
        return score;
    }

    public static double bm25(Stats s, List<String> terms, int doc) {
        double score = 0;
        double norm = K1 * (1 - B + B * s.docLen(doc) / s.avgLen());
        for (String t : terms) {
            int tf = s.tf(t, doc), df = s.df(t);
            if (tf == 0 || df == 0) continue;
            double idf = Math.log(1 + (s.docCount() - df + 0.5) / (df + 0.5));
            score += idf * tf * (K1 + 1) / (tf + norm);
        }
        return score;
    }

    public static List<Hit> top(int[] candidates, int k, IntToDoubleFunction scorer) {
        List<Hit> hits = new ArrayList<>(candidates.length);
        for (int d : candidates) hits.add(new Hit(d, scorer.applyAsDouble(d)));
        hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparingInt(Hit::doc));
        return hits.subList(0, Math.min(k, hits.size()));
    }
}
