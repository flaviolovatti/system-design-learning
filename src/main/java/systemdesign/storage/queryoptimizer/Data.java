package systemdesign.storage.queryoptimizer;

import java.util.Arrays;

/**
 * Tabelas sintéticas em memória, em colunas (um int[] por coluna), geradas com semente fixa.
 *
 * <ul>
 *   <li>clientes: 100.000 linhas, 80 por página (1.250 páginas). Estado sorteado com peso
 *       (SP 22%), cidade sorteada dentro do estado (a capital é a mais provável). Cidade
 *       determina o estado: as duas colunas são correlacionadas de propósito.</li>
 *   <li>pedidos: 500.000 linhas, 50 por página (10.000 páginas), gravadas em ordem de dia
 *       (como uma tabela que só recebe inserções). Valor log-normal (mediana R$ 150),
 *       cliente uniforme, status que depende do dia (pendente só nos últimos 20 dias).</li>
 *   <li>itens: 1 a 5 por pedido, 100 por página, produto concentrado nos ids baixos.</li>
 * </ul>
 */
final class Data {
    static final String[] UF = {"SP", "MG", "RJ", "BA", "PR", "RS", "PE", "CE", "PA", "SC", "MA", "GO", "AM", "ES",
            "PB", "RN", "MT", "AL", "PI", "DF", "MS", "SE", "RO", "TO", "AC", "AP", "RR"};
    static final int SP = 0, RJ = 2, AC = 24;
    static final String[] STATUS = {"entregue", "enviado", "cancelado", "devolvido", "pendente", "estorno"};
    static final int ENTREGUE = 0, ENVIADO = 1, CANCELADO = 2, DEVOLVIDO = 3, PENDENTE = 4, ESTORNO = 5;

    static final int CLIENTES = 100_000, PEDIDOS = 500_000, CIDADES = 1_000, PRODUTOS = 5_000, DIAS = 365;
    static final int ROWS_CLI = 80, ROWS_PED = 50, ROWS_ITEM = 100;

    final int[] ufFirstCity = new int[UF.length];
    final int[] ufCities = new int[UF.length];
    final int[] cityUf = new int[CIDADES];

    final int[] cliEstado = new int[CLIENTES];
    final int[] cliCidade = new int[CLIENTES];

    final int[] pedCliente = new int[PEDIDOS];
    final int[] pedValor = new int[PEDIDOS];
    final int[] pedDia = new int[PEDIDOS];
    final int[] pedStatus = new int[PEDIDOS];

    final int[] itemPedido;
    final int[] itemProduto;

    Data(long seed) {
        Rng rng = new Rng(seed);
        // cidades por estado: SP 100, MG 90, RJ 40, BA 60, PR 50, RS 50, os outros 29 (o último 30)
        int[] cities = new int[UF.length];
        int[] big = {100, 90, 40, 60, 50, 50};
        for (int u = 0; u < UF.length; u++) cities[u] = u < big.length ? big[u] : 29;
        cities[UF.length - 1] = 30;
        int c = 0;
        for (int u = 0; u < UF.length; u++) {
            ufFirstCity[u] = c;
            ufCities[u] = cities[u];
            for (int r = 0; r < cities[u]; r++) cityUf[c++] = u;
        }
        // peso dos estados: SP 22%, MG 10%, RJ 8%, BA 7%, PR 6%, RS 6%, os outros 21 dividem 41%
        double[] w = new double[UF.length];
        double[] bigW = {0.22, 0.10, 0.08, 0.07, 0.06, 0.06};
        for (int u = 0; u < UF.length; u++) w[u] = u < bigW.length ? bigW[u] : 0.41 / 21;
        double[] cumUf = cumulative(w);
        double[][] cumCity = new double[UF.length][];
        for (int u = 0; u < UF.length; u++) {
            double[] cw = new double[cities[u]];
            for (int r = 0; r < cw.length; r++) cw[r] = 1.0 / (r + 1); // a capital (r = 0) é a mais provável
            cumCity[u] = cumulative(cw);
        }
        for (int i = 0; i < CLIENTES; i++) {
            int u = pick(cumUf, rng.unit());
            cliEstado[i] = u;
            cliCidade[i] = ufFirstCity[u] + pick(cumCity[u], rng.unit());
        }
        // pedidos em ordem de dia
        for (int i = 0; i < PEDIDOS; i++) {
            int dia = (int) ((long) i * DIAS / PEDIDOS);
            pedDia[i] = dia;
            pedCliente[i] = rng.below(CLIENTES);
            pedValor[i] = (int) Math.max(1, Math.round(StrictMath.exp(StrictMath.log(150) + rng.gauss())));
            double u = rng.unit();
            if (dia < DIAS - 20) {
                pedStatus[i] = u < 0.92 ? ENTREGUE : u < 0.96 ? CANCELADO : u < 0.999 ? DEVOLVIDO : ESTORNO;
            } else {
                pedStatus[i] = u < 0.45 ? PENDENTE : u < 0.75 ? ENVIADO : u < 0.95 ? ENTREGUE : CANCELADO;
            }
        }
        int[] ip = new int[PEDIDOS * 5];
        int[] pr = new int[PEDIDOS * 5];
        int n = 0;
        for (int p = 0; p < PEDIDOS; p++) {
            int k = 1 + rng.below(5);
            for (int j = 0; j < k; j++) {
                double u = rng.unit();
                ip[n] = p;
                pr[n] = (int) (PRODUTOS * u * u);
                n++;
            }
        }
        itemPedido = Arrays.copyOf(ip, n);
        itemProduto = Arrays.copyOf(pr, n);
    }

    String cityName(int city) {
        if (city == ufFirstCity[SP]) return "São Paulo";
        if (city == ufFirstCity[SP] + 1) return "Campinas";
        if (city == ufFirstCity[AC]) return "Rio Branco";
        return "cidade-" + city;
    }

    static int pages(int rows, int perPage) {
        return (rows + perPage - 1) / perPage;
    }

    private static double[] cumulative(double[] w) {
        double sum = 0;
        for (double x : w) sum += x;
        double[] c = new double[w.length];
        double acc = 0;
        for (int i = 0; i < w.length; i++) {
            acc += w[i] / sum;
            c[i] = acc;
        }
        c[w.length - 1] = 1.0;
        return c;
    }

    private static int pick(double[] cum, double u) {
        int lo = 0, hi = cum.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (u < cum[mid]) hi = mid; else lo = mid + 1;
        }
        return lo;
    }
}
