package systemdesign.casestudies.autocomplete;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Log sintético de buscas.
 *
 * As buscas distintas vêm de categorias com gramática própria ("previsao do tempo {cidade} {quando}",
 * "{servico} em {cidade} {filtro}", "{acao} {aparelho} {condicao}"...). Cada lista está em ordem de
 * popularidade e cada posição tem peso 1/(i+1)^0,9; o peso de uma busca é o produto dos pesos das suas
 * partes, vezes o peso da categoria. O resultado tem a cauda longa de um buscador de verdade, e as
 * buscas mais comuns são as naturais ("previsao do tempo sao paulo", "restaurante em sao paulo").
 * Tudo em minúsculas e sem acento, que é como o índice guarda as chaves.
 */
final class QueryLog {

    static final String[] CITIES = {"sao paulo", "rio de janeiro", "brasilia", "salvador", "fortaleza", "belo horizonte",
            "manaus", "curitiba", "recife", "goiania", "porto alegre", "belem", "guarulhos", "campinas", "sao luis", "maceio",
            "campo grande", "sao goncalo", "teresina", "joao pessoa", "sao bernardo do campo", "duque de caxias", "natal",
            "santo andre", "osasco", "ribeirao preto", "uberlandia", "sorocaba", "contagem", "aracaju", "feira de santana",
            "cuiaba", "joinville", "juiz de fora", "londrina", "aparecida de goiania", "niteroi", "porto velho", "ananindeua",
            "serra", "caxias do sul", "florianopolis", "macapa", "vila velha", "mogi das cruzes", "sao jose dos campos",
            "santos", "diadema", "jaboatao", "betim", "campina grande", "olinda", "carapicuiba", "piracicaba", "montes claros",
            "jundiai", "maringa", "bauru", "anapolis", "vitoria"};

    private record Category(double weight, String format, String[][] parts) {
    }

    private static final Category[] CATEGORIES = {
            new Category(5.0, "%s %s %s", new String[][]{{"previsao do tempo", "vai chover em", "temperatura em"}, CITIES,
                    {"", "hoje", "amanha", "fim de semana", "agora", "proximos dias"}}),
            new Category(4.0, "%s em %s %s", new String[][]{{"restaurante", "pizzaria", "farmacia", "mercado", "hamburgueria",
                    "academia", "padaria", "hotel", "pet shop", "dentista", "oficina mecanica", "barbearia", "cinema", "pousada",
                    "salao de beleza", "lavanderia", "cafeteria", "sorveteria", "bar", "acougue"}, CITIES,
                    {"", "aberto agora", "24 horas", "barato", "delivery", "bem avaliado", "com estacionamento", "para criancas"}}),
            new Category(3.0, "%s %s %s", new String[][]{{"preco do", "comprar", "capa para", "carregador para", "review do",
                    "pelicula para", "ficha tecnica do", "bateria do"}, {"iphone 15", "iphone 16", "galaxy s24", "galaxy a55",
                    "moto g84", "redmi note 13", "poco x6", "iphone 14", "galaxy a15", "moto g54", "notebook dell", "notebook lenovo",
                    "macbook air", "ipad", "kindle", "smart tv samsung", "tv lg 55", "fone jbl", "airpods", "playstation 5",
                    "xbox series s", "nintendo switch", "apple watch", "galaxy watch", "echo dot", "monitor gamer", "mouse gamer",
                    "teclado mecanico", "cadeira gamer", "impressora hp"}, {"", "usado", "barato", "novo", "promocao", "2026", "black friday"}}),
            new Category(2.5, "%s %s %s", new String[][]{{"receita de", "como fazer"}, {"bolo de chocolate", "bolo de cenoura",
                    "pao caseiro", "frango assado", "lasanha", "pudim", "brigadeiro", "strogonoff", "panqueca", "coxinha",
                    "torta de limao", "arroz", "feijao", "pizza caseira", "escondidinho", "mousse de maracuja", "sopa de legumes",
                    "moqueca", "farofa", "pao de queijo", "omelete", "salpicao", "bolo de fuba", "quindim", "cuscuz"},
                    {"", "facil", "rapido", "fit", "na airfryer", "simples", "sem gluten", "de liquidificador", "vegano", "caseiro"}}),
            new Category(2.0, "%s %s %s", new String[][]{{"vaga de", "emprego de", "salario de", "curso de"}, {"motorista",
                    "auxiliar administrativo", "vendedor", "enfermeiro", "professor", "recepcionista", "estagio", "programador",
                    "analista de dados", "operador de caixa", "eletricista", "cozinheiro", "jovem aprendiz", "atendente",
                    "auxiliar de limpeza", "tecnico de enfermagem", "designer", "contador", "engenheiro civil", "seguranca"},
                    CITIES}),
            new Category(1.6, "%s %s %s", new String[][]{{"passagem para", "voo para", "hotel em", "o que fazer em", "pacote para",
                    "onibus para"}, {"sao paulo", "rio de janeiro", "salvador", "fortaleza", "recife", "natal", "maceio",
                    "florianopolis", "gramado", "foz do iguacu", "porto seguro", "buenos aires", "lisboa", "orlando", "santiago",
                    "paris", "nova york", "cancun", "porto de galinhas", "bonito", "jericoacoara", "fernando de noronha",
                    "campos do jordao", "ubatuba", "balneario camboriu"}, {"", "barata", "em janeiro", "em julho", "no carnaval",
                    "com criancas", "promocao"}}),
            new Category(1.4, "%s %s %s", new String[][]{{"jogo do", "resultado do", "escalacao do", "proximo jogo do",
                    "onde assistir jogo do", "noticias do"}, {"flamengo", "corinthians", "palmeiras", "sao paulo", "vasco",
                    "gremio", "internacional", "cruzeiro", "atletico mineiro", "santos", "botafogo", "fluminense", "bahia",
                    "fortaleza", "athletico paranaense", "sport", "ceara", "vitoria", "coritiba", "goias"},
                    {"", "hoje", "ao vivo", "amanha", "ontem"}}),
            new Category(1.2, "%s %s %s", new String[][]{{"como limpar", "como tirar", "como trocar", "como consertar",
                    "como instalar"}, {"sofa", "tenis branco", "geladeira", "air fryer", "microondas", "chuveiro", "torneira",
                    "tela do celular", "mancha de roupa", "fogao", "maquina de lavar", "ar condicionado", "colchao", "tapete",
                    "vidro", "panela queimada", "pneu", "resistencia do chuveiro", "fechadura", "lampada"},
                    {"", "em casa", "sozinho", "rapido", "sem gastar"}}),
            new Category(1.0, "%s %s %s", new String[][]{{"sintomas de", "remedio para", "tratamento para", "o que e"},
                    {"dengue", "gripe", "covid", "sinusite", "rinite", "ansiedade", "enxaqueca", "gastrite", "pressao alta",
                    "diabetes", "colesterol alto", "infeccao urinaria", "dor nas costas", "insonia", "alergia", "conjuntivite",
                    "anemia", "labirintite", "tendinite", "candidiase"}, {"", "em criancas", "em idosos", "natural", "rapido"}}),
            new Category(0.25, "%s %s %s", new String[][]{{"como hackear", "como clonar"}, {"whatsapp", "instagram", "wifi",
                    "celular", "facebook", "cartao", "conta de banco", "email"}, {"", "de graca", "pelo celular", "sem programa"}}),
    };

    /** Assuntos cujas buscas a política do produto não deixa aparecer como sugestão. */
    static final String[] BLOCKED_TOPICS = {"como hackear", "como clonar"};

    final String[] queries;          // buscas distintas, da mais para a menos popular
    final double[] share;            // fração das buscas que vai para cada uma
    private final double[] cdf;

    QueryLog(long seed) {
        java.util.Map<String, Double> merged = new java.util.LinkedHashMap<>();   // a mesma busca pode vir de duas categorias
        for (Category c : CATEGORIES) {
            String[][] p = c.parts();
            for (int a = 0; a < p[0].length; a++)
                for (int b = 0; b < p[1].length; b++)
                    for (int d = 0; d < p[2].length; d++) {
                        String q = String.format(c.format(), p[0][a], p[1][b], p[2][d]).trim().replaceAll(" +", " ");
                        merged.merge(q, c.weight() * w(a) * w(b) * w(d), Double::sum);
                    }
        }
        List<String> text = new ArrayList<>(merged.keySet());
        List<Double> weight = new ArrayList<>(merged.values());
        Integer[] order = new Integer[text.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingDouble((Integer i) -> -weight.get(i)).thenComparing(text::get));
        queries = new String[order.length];
        share = new double[order.length];
        cdf = new double[order.length];
        double sum = 0;
        for (double x : weight) sum += x;
        double acc = 0;
        for (int r = 0; r < order.length; r++) {
            queries[r] = text.get(order[r]);
            share[r] = weight.get(order[r]) / sum;
            acc += share[r];
            cdf[r] = acc;
        }
    }

    private static double w(int position) {
        return 1 / Math.pow(position + 1, 0.9);
    }

    int size() {
        return queries.length;
    }

    /** Sorteia uma busca (índice) segundo a popularidade. */
    int sample(Random rnd) {
        int i = Arrays.binarySearch(cdf, rnd.nextDouble());
        return Math.min(queries.length - 1, i >= 0 ? i : -i - 1);
    }

    /** Conta as buscas de um log de {@code searches} entradas: é o "MapReduce" offline. */
    long[] count(int searches, long seed) {
        Random rnd = new Random(seed);
        long[] c = new long[queries.length];
        for (int i = 0; i < searches; i++) c[sample(rnd)]++;
        return c;
    }

    int indexOf(String q) {
        for (int i = 0; i < queries.length; i++) if (queries[i].equals(q)) return i;
        return -1;
    }

    static boolean blocked(String q) {
        for (String b : BLOCKED_TOPICS) if (q.startsWith(b)) return true;
        return false;
    }
}
