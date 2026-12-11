package systemdesign.storage.invertedindex;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Corpus sintético em português, determinístico para uma semente.
 *
 * Cada documento tem um assunto (tecnologia, finanças, esportes, culinária, viagem). As palavras saem de um
 * vocabulário por assunto com frequência Zipf (poucas muito comuns, muitas raras), no singular ou no plural,
 * com maiúscula no começo da frase e, às vezes, digitadas sem acento ("cartao"), como em texto informal.
 * Algumas frases fixas aparecem de propósito ("banco de dados", "cartão de crédito").
 *
 * Além do vocabulário por assunto, uma CAUDA LONGA de 20 mil palavras raras (nomes, marcas, termos técnicos,
 * aqui inventados com sílabas), sorteadas também por Zipf: como num acervo real, a maioria dos termos distintos
 * aparece em poucos documentos.
 *
 * O gerador guarda, para cada documento, os LEMAS que usou (a palavra no dicionário, sem flexão nem erro de
 * grafia). Isso dá a "verdade" para medir recall e precisão de cada configuração do analisador.
 */
public final class Corpus {

    public record Doc(int id, String topic, String text, Set<String> lemmas) {
    }

    static final String[] TOPICS = {"tecnologia", "finanças", "esportes", "culinária", "viagem"};

    /** "singular|plural". O lema é o singular. */
    static final String[][] VOCAB = {
            {"banco|bancos", "dado|dados", "servidor|servidores", "nuvem|nuvens", "rede|redes", "aplicação|aplicações", "usuário|usuários",
                    "sistema|sistemas", "consulta|consultas", "índice|índices", "busca|buscas", "código|códigos", "linguagem|linguagens",
                    "memória|memórias", "disco|discos", "cache|caches", "latência|latências", "segurança|seguranças", "senha|senhas",
                    "arquivo|arquivos", "tabela|tabelas", "versão|versões", "função|funções", "erro|erros"},
            {"cartão|cartões", "crédito|créditos", "débito|débitos", "taxa|taxas", "juro|juros", "conta|contas", "banco|bancos",
                    "pagamento|pagamentos", "fatura|faturas", "investimento|investimentos", "ação|ações", "mercado|mercados",
                    "inflação|inflações", "dólar|dólares", "economia|economias", "país|países", "imposto|impostos", "salário|salários",
                    "empréstimo|empréstimos", "parcela|parcelas"},
            {"futebol|futebóis", "copa|copas", "mundo|mundos", "time|times", "jogador|jogadores", "gol|gols", "partida|partidas",
                    "campeonato|campeonatos", "técnico|técnicos", "estádio|estádios", "torcida|torcidas", "vitória|vitórias",
                    "derrota|derrotas", "seleção|seleções", "treino|treinos", "país|países", "título|títulos", "final|finais"},
            {"receita|receitas", "pão|pães", "queijo|queijos", "café|cafés", "bolo|bolos", "forno|fornos", "massa|massas",
                    "molho|molhos", "tomate|tomates", "feijão|feijões", "arroz|arrozes", "cozinha|cozinhas", "sabor|sabores",
                    "prato|pratos", "ingrediente|ingredientes", "colher|colheres", "pai|pais", "família|famílias"},
            {"viagem|viagens", "hotel|hotéis", "praia|praias", "cidade|cidades", "voo|voos", "passagem|passagens", "mala|malas",
                    "roteiro|roteiros", "turismo|turismos", "ônibus|ônibus", "trem|trens", "mapa|mapas", "país|países", "pai|pais",
                    "família|famílias", "férias|férias", "museu|museus", "passeio|passeios"},
    };
    static final String[] GENERAL = {"novo|novos", "grande|grandes", "melhor|melhores", "hoje|hoje", "ano|anos", "dia|dias",
            "tempo|tempos", "forma|formas", "parte|partes", "caso|casos", "vida|vidas", "trabalho|trabalhos", "pessoa|pessoas",
            "rápido|rápidos", "rapidamente|rapidamente", "fácil|fáceis", "facilmente|facilmente", "problema|problemas"};
    static final String[] STOP = {"de", "a", "o", "e", "que", "do", "da", "em", "um", "para", "com", "uma", "os", "no", "se", "na", "por", "mais", "as", "dos"};
    static final String[][] PHRASES = {
            {"banco de dados", "banco", "dado"}, {"cartão de crédito", "cartão", "crédito"}, {"taxa de juros", "taxa", "juro"},
            {"copa do mundo", "copa", "mundo"}, {"pão de queijo", "pão", "queijo"}, {"passagem de ônibus", "passagem", "ônibus"}};

    private Corpus() {
    }

    static final int TAIL = 20_000;
    static final String[] SYLLABLES = {"ba", "ca", "de", "li", "mo", "nu", "ra", "se", "to", "vi", "xa", "zu", "pe", "lo", "fi", "gu", "ta", "ne"};

    public static List<Doc> generate(int n, long seed) {
        Random rnd = new Random(seed);
        String[] tail = tailWords(new Random(seed + 1));
        double[] tailCdf = zipfCdf(TAIL);
        List<Doc> docs = new ArrayList<>(n);
        for (int id = 0; id < n; id++) {
            int t = rnd.nextInt(TOPICS.length);
            int len = (int) Math.max(15, Math.min(400, Math.exp(4.2 + 0.6 * rnd.nextGaussian())));
            StringBuilder sb = new StringBuilder();
            Set<String> lemmas = new HashSet<>();
            boolean sentenceStart = true;
            for (int w = 0; w < len; w++) {
                String word;
                double r = rnd.nextDouble();
                if (r < 0.30) {
                    word = STOP[zipf(rnd, STOP.length)];
                } else if (r < 0.36) {
                    word = tail[sample(rnd, tailCdf)];                                  // cauda longa: termos raros
                    lemmas.add(word);
                } else if (r < 0.39) {
                    String[] ph = PHRASES[t == 0 ? 0 : t == 1 ? 1 + rnd.nextInt(2) : t == 2 ? 3 : t == 3 ? 4 : 5];
                    word = ph[0];
                    lemmas.add(ph[1]);
                    lemmas.add(ph[2]);
                } else {
                    String[] vocab = r < 0.87 ? VOCAB[t] : r < 0.95 ? GENERAL : VOCAB[rnd.nextInt(VOCAB.length)];
                    String[] forms = vocab[zipf(rnd, vocab.length)].split("\\|");
                    lemmas.add(forms[0]);
                    word = rnd.nextDouble() < 0.65 ? forms[0] : forms[1];
                    if (rnd.nextDouble() < 0.12) word = Analyzer.fold(word);          // digitado sem acento
                }
                if (sentenceStart) word = Character.toUpperCase(word.charAt(0)) + word.substring(1);
                sb.append(word);
                sentenceStart = rnd.nextDouble() < 0.08;
                sb.append(sentenceStart ? ". " : " ");
            }
            docs.add(new Doc(id, TOPICS[t], sb.toString().trim(), lemmas));
        }
        return docs;
    }

    static String[] tailWords(Random rnd) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        while (set.size() < TAIL) {
            StringBuilder sb = new StringBuilder();
            int syl = 2 + rnd.nextInt(3);
            for (int i = 0; i < syl; i++) sb.append(SYLLABLES[rnd.nextInt(SYLLABLES.length)]);
            if (sb.length() > 4) set.add(sb.toString());
        }
        return set.toArray(String[]::new);
    }

    static double[] zipfCdf(int n) {
        double[] cdf = new double[n];
        double acc = 0;
        for (int i = 0; i < n; i++) { acc += 1.0 / (i + 1); cdf[i] = acc; }
        for (int i = 0; i < n; i++) cdf[i] /= acc;
        return cdf;
    }

    static int sample(Random rnd, double[] cdf) {
        int i = java.util.Arrays.binarySearch(cdf, rnd.nextDouble());
        return Math.min(cdf.length - 1, i >= 0 ? i : -i - 1);
    }

    /** Índice Zipf (s = 1) em [0, n). */
    static int zipf(Random rnd, int n) {
        double h = 0;
        for (int i = 1; i <= n; i++) h += 1.0 / i;
        double u = rnd.nextDouble() * h, acc = 0;
        for (int i = 1; i <= n; i++) {
            acc += 1.0 / i;
            if (u <= acc) return i - 1;
        }
        return n - 1;
    }
}
