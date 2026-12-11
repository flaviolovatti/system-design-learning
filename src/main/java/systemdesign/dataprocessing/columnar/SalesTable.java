package systemdesign.dataprocessing.columnar;

import java.util.Random;

/**
 * Uma tabela de vendas de um ano, guardada em colunas (um array por coluna).
 *
 * As linhas chegam em ordem de tempo, como num sistema real: order_id e data crescem. As colunas de
 * texto (região, categoria, pagamento, canal, status) são guardadas como códigos de um dicionário
 * pequeno, mas o "tamanho sem compressão" conta o texto por extenso, como ele ficaria numa linha.
 *
 * O formato das colunas é simples de propósito: long[] para tudo. Isso não muda o que se mede aqui:
 * os tamanhos em bytes vêm das larguras declaradas e das codificações, não da memória da JVM.
 */
public final class SalesTable {

    /** Uma coluna: nome, largura em bytes numa linha (sem compressão) e, se for texto, o dicionário. */
    public record Column(String name, int width, String[] dictionary) {
        boolean isText() {
            return dictionary != null;
        }
    }

    static final String[] REGIONS = {"Norte", "Nordeste", "Centro-Oeste", "Sudeste", "Sul"};
    static final String[] CATEGORIES = {"eletrônicos", "celulares", "informática", "games", "livros", "papelaria", "moda", "calçados",
            "beleza", "perfumaria", "casa", "cozinha", "móveis", "jardim", "brinquedos", "esporte", "pet", "mercado", "bebidas", "automotivo"};
    static final String[] PAYMENTS = {"pix", "crédito", "débito", "boleto"};
    static final String[] CHANNELS = {"loja", "site", "app"};
    static final String[] STATUSES = {"entregue", "cancelado", "devolvido"};

    public static final Column[] COLUMNS = {
            new Column("order_id", 8, null),
            new Column("data", 4, null),
            new Column("hora", 4, null),
            new Column("loja", 4, null),
            new Column("regiao", 12, REGIONS),
            new Column("produto", 4, null),
            new Column("categoria", 16, CATEGORIES),
            new Column("cliente", 8, null),
            new Column("quantidade", 2, null),
            new Column("preco", 4, null),
            new Column("desconto", 1, null),
            new Column("total", 8, null),
            new Column("pagamento", 10, PAYMENTS),
            new Column("canal", 8, CHANNELS),
            new Column("status", 10, STATUSES),
            new Column("frete", 4, null),
    };

    public static final int ORDER_ID = 0, DATE = 1, TIME = 2, STORE = 3, REGION = 4, PRODUCT = 5, CATEGORY = 6, CUSTOMER = 7,
            QTY = 8, PRICE = 9, DISCOUNT = 10, TOTAL = 11, PAYMENT = 12, CHANNEL = 13, STATUS = 14, SHIPPING = 15;

    public final int rows;
    public final long[][] cols;

    private SalesTable(int rows, long[][] cols) {
        this.rows = rows;
        this.cols = cols;
    }

    public static int rowWidth() {
        int w = 0;
        for (Column c : COLUMNS) w += c.width();
        return w;
    }

    /** Gera {@code n} vendas de 2025 em ordem de tempo, determinístico para a semente. */
    public static SalesTable generate(int n, long seed) {
        Random rnd = new Random(seed);
        long[][] c = new long[COLUMNS.length][n];
        int stores = 500, products = 20_000;
        int[] storeRegion = new int[stores];
        double[] regionWeight = {0.08, 0.22, 0.10, 0.45, 0.15};
        for (int s = 0; s < stores; s++) storeRegion[s] = pick(rnd, regionWeight);
        int[] productCategory = new int[products];
        int[] productPrice = new int[products];
        for (int p = 0; p < products; p++) {
            productCategory[p] = rnd.nextInt(CATEGORIES.length);
            productPrice[p] = 500 + (int) Math.round(Math.exp(rnd.nextDouble() * Math.log(100)) * 490);   // R$ 5 a ~R$ 490
        }
        // vendas por dia com sazonalidade semanal e um pico em novembro (Black Friday)
        double[] dayWeight = new double[365];
        double sum = 0;
        for (int d = 0; d < 365; d++) {
            dayWeight[d] = 1 + 0.25 * Math.sin(2 * Math.PI * d / 7) + (d >= 325 && d <= 332 ? 2.5 : 0);
            sum += dayWeight[d];
        }
        long orderId = 10_000_000;
        int row = 0;
        for (int d = 0; d < 365 && row < n; d++) {
            int count = d == 364 ? n - row : (int) Math.round(n * dayWeight[d] / sum);
            count = Math.min(count, n - row);
            int[] times = new int[count];
            for (int i = 0; i < count; i++) times[i] = rnd.nextInt(86_400);
            java.util.Arrays.sort(times);
            for (int i = 0; i < count; i++, row++) {
                orderId += 1 + rnd.nextInt(3);
                int store = zipf(rnd, stores, 0.8);
                int product = zipf(rnd, products, 1.0);
                int qty = rnd.nextDouble() < 0.7 ? 1 : 2 + rnd.nextInt(rnd.nextDouble() < 0.8 ? 2 : 9);
                int disc = rnd.nextDouble() < 0.7 ? 0 : 5 * (1 + rnd.nextInt(4));
                int channel = pick(rnd, new double[]{0.35, 0.40, 0.25});
                long total = (long) qty * productPrice[product] * (100 - disc) / 100;
                c[ORDER_ID][row] = orderId;
                c[DATE][row] = 20_089 + d;                 // dias desde 1970 (2025-01-01 = 20089)
                c[TIME][row] = times[i];
                c[STORE][row] = store;
                c[REGION][row] = storeRegion[store];
                c[PRODUCT][row] = product;
                c[CATEGORY][row] = productCategory[product];
                c[CUSTOMER][row] = 1_000_000_000L + rnd.nextInt(2_000_000);
                c[QTY][row] = qty;
                c[PRICE][row] = productPrice[product];
                c[DISCOUNT][row] = disc;
                c[TOTAL][row] = total;
                c[PAYMENT][row] = pick(rnd, new double[]{0.45, 0.35, 0.12, 0.08});
                c[CHANNEL][row] = channel;
                c[STATUS][row] = pick(rnd, new double[]{0.92, 0.05, 0.03});
                c[SHIPPING][row] = channel == 0 ? 0 : 990 + 100 * rnd.nextInt(21);
            }
        }
        return new SalesTable(n, c);
    }

    /** A mesma tabela com as linhas reordenadas por (região, categoria, data). */
    public SalesTable sortedBy(int... keys) {
        Integer[] idx = new Integer[rows];
        for (int i = 0; i < rows; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> {
            for (int k : keys) {
                int cmp = Long.compare(cols[k][a], cols[k][b]);
                if (cmp != 0) return cmp;
            }
            return Integer.compare(a, b);
        });
        long[][] c = new long[cols.length][rows];
        for (int col = 0; col < cols.length; col++) for (int i = 0; i < rows; i++) c[col][i] = cols[col][idx[i]];
        return new SalesTable(rows, c);
    }

    private static int pick(Random rnd, double[] w) {
        double x = rnd.nextDouble(), acc = 0;
        for (int i = 0; i < w.length; i++) {
            acc += w[i];
            if (x < acc) return i;
        }
        return w.length - 1;
    }

    /** Zipf aproximado por inversão da distribuição contínua: poucos itens muito populares. */
    private static int zipf(Random rnd, int n, double s) {
        double u = rnd.nextDouble();
        if (s == 1.0) return (int) Math.min(n - 1, Math.floor(Math.exp(u * Math.log(n + 1)) - 1));
        double a = 1 - s;
        return (int) Math.min(n - 1, Math.floor(Math.pow(u * (Math.pow(n + 1, a) - 1) + 1, 1 / a) - 1));
    }
}
