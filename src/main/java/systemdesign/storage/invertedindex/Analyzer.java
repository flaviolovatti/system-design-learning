package systemdesign.storage.invertedindex;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Análise de texto: transforma um texto em termos. O MESMO analisador roda na indexação e na consulta;
 * se os dois lados não tratarem o texto igual, "Cartões" na consulta nunca encontra "cartão" no documento.
 *
 * Etapas (cada uma pode ser ligada ou desligada, para medir o efeito em recall e precisão):
 *  1. tokenizar: quebrar em sequências de letras e dígitos;
 *  2. minúsculas;
 *  3. tirar acentos ("cartão" → "cartao"): junta grafias, mas também junta palavras diferentes ("país" e "pais");
 *  4. stopwords: descartar palavras muito comuns ("de", "a", "o"); a POSIÇÃO continua contando, para a busca
 *     por frase saber que havia uma palavra no meio;
 *  5. stemming leve: reduzir plural e algumas terminações ao radical ("cartões" → "cartao"). É uma heurística:
 *     erra para mais (junta o que não devia) e para menos.
 */
public final class Analyzer {

    public record Options(boolean lowercase, boolean foldAccents, boolean stopwords, boolean stem) {
        public static final Options NONE = new Options(false, false, false, false);
        public static final Options FULL = new Options(true, true, true, true);
    }

    /** Um termo e a posição dele no texto original (contando também as stopwords descartadas). */
    public record Token(String term, int position) {
    }

    static final Set<String> STOPWORDS = Set.of(
            "a", "o", "as", "os", "de", "da", "do", "das", "dos", "e", "em", "no", "na", "nos", "nas",
            "um", "uma", "para", "por", "com", "que", "se", "ao", "ou", "mais", "como", "sua", "seu", "foi", "ja");

    private final Options opt;

    public Analyzer(Options opt) {
        this.opt = opt;
    }

    public Options options() {
        return opt;
    }

    public List<Token> analyze(String text) {
        List<Token> out = new ArrayList<>();
        int pos = 0, i = 0, n = text.length();
        while (i < n) {
            while (i < n && !Character.isLetterOrDigit(text.charAt(i))) i++;
            int start = i;
            while (i < n && Character.isLetterOrDigit(text.charAt(i))) i++;
            if (start == i) break;
            String w = text.substring(start, i);
            if (opt.lowercase) w = w.toLowerCase(Locale.ROOT);
            if (opt.foldAccents) w = fold(w);
            int p = pos++;
            if (opt.stopwords && STOPWORDS.contains(fold(w.toLowerCase(Locale.ROOT)))) continue;
            if (opt.stem) w = stem(w);
            out.add(new Token(w, p));
        }
        return out;
    }

    public List<String> terms(String text) {
        return analyze(text).stream().map(Token::term).toList();
    }

    static String fold(String w) {
        String d = Normalizer.normalize(w, Normalizer.Form.NFD);
        StringBuilder sb = new StringBuilder(d.length());
        for (int i = 0; i < d.length(); i++) {
            char c = d.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Stemmer leve para português (inspirado nas primeiras regras do RSLP). Uma regra por palavra, a primeira que casar.
     * Funciona com ou sem acento, porque a consulta e o documento passam pelo mesmo caminho.
     */
    static String stem(String w) {
        if (w.length() <= 3) return w;
        String[][] rules = {
                {"ções", "ção"}, {"coes", "cao"}, {"ões", "ão"}, {"oes", "ao"}, {"ães", "ão"}, {"aes", "ao"},
                {"mente", ""}, {"ais", "al"}, {"éis", "el"}, {"eis", "el"}, {"ns", "m"},
                {"res", "r"}, {"zes", "z"}, {"ses", "s"},
        };
        for (String[] r : rules) {
            if (w.endsWith(r[0]) && w.length() - r[0].length() >= 2) return w.substring(0, w.length() - r[0].length()) + r[1];
        }
        if (w.endsWith("s") && !w.endsWith("ss")) return w.substring(0, w.length() - 1);
        return w;
    }
}
