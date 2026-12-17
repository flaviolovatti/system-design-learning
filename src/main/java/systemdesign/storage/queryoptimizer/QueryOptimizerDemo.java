package systemdesign.storage.queryoptimizer;

import static systemdesign.common.Console.title;

import java.math.BigInteger;
import java.util.Locale;

/**
 * Otimizador de consultas baseado em custo, sobre tabelas sintéticas em memória.
 * O executor conta páginas (sequenciais e aleatórias), tuplas e operações; o custo medido aplica
 * a essas contagens os mesmos pesos que o planejador usa para estimar (padrões do Postgres).
 */
public final class QueryOptimizerDemo {
    static final Locale BR = Locale.forLanguageTag("pt-BR");
    static final int CLI_PAGES = Data.pages(Data.CLIENTES, Data.ROWS_CLI);
    static final int PED_PAGES = Data.pages(Data.PEDIDOS, Data.ROWS_PED);

    private QueryOptimizerDemo() {
    }

    public static void main(String[] args) {
        Data d = new Data(90);
        int[] ids = new int[Data.CLIENTES];
        for (int i = 0; i < ids.length; i++) ids[i] = i;
        Index ixCliId = new Index("clientes(id)", ids, Data.CLIENTES, Data.ROWS_CLI);
        Index ixValor = new Index("pedidos(valor)", d.pedValor, Data.PEDIDOS, Data.ROWS_PED);
        Index ixDia = new Index("pedidos(dia)", d.pedDia, Data.PEDIDOS, Data.ROWS_PED);
        Stats sValor = Stats.analyze(d.pedValor, Data.PEDIDOS, 100, 901);
        Stats sDia = Stats.analyze(d.pedDia, Data.PEDIDOS, 100, 902);
        Stats sStatus = Stats.analyze(d.pedStatus, Data.PEDIDOS, 100, 903);
        Stats sPedCli = Stats.analyze(d.pedCliente, Data.PEDIDOS, 100, 904);
        Stats sEstado = Stats.analyze(d.cliEstado, Data.CLIENTES, 100, 905);
        Stats sCidade = Stats.analyze(d.cliCidade, Data.CLIENTES, 100, 906);
        Stats sProduto = Stats.analyze(d.itemProduto, d.itemProduto.length, 100, 907);
        Stats sItemPed = Stats.analyze(d.itemPedido, d.itemPedido.length, 100, 908);

        System.out.println("Tabelas: clientes " + n0(Data.CLIENTES) + " linhas (" + n0(CLI_PAGES) + " páginas), pedidos "
                + n0(Data.PEDIDOS) + " (" + n0(PED_PAGES) + " páginas), itens " + n0(d.itemPedido.length) + " ("
                + n0(Data.pages(d.itemPedido.length, Data.ROWS_ITEM)) + " páginas).");
        System.out.println("Pesos de custo: seq_page 1 · random_page 4 · cpu_tuple 0,01 · cpu_index_tuple 0,005 · cpu_operator 0,0025.");

        scenario1(d, sValor, sEstado, sPedCli, sProduto);
        scenario2(d, sValor, sStatus, sCidade, sPedCli, sEstado);
        scenario3(ixValor, ixDia, sValor, sDia);
        scenario4(d, ixCliId);
        scenario5();
        scenario6(d, sEstado, sCidade, sStatus, sDia, sPedCli, sItemPed);
        scenario7(d, ixCliId, ixDia);
        scenario8(ixValor, sValor);
    }

    // ------------------------------------------------------------------------------------------
    static void scenario1(Data d, Stats sValor, Stats sEstado, Stats sPedCli, Stats sProduto) {
        title("1. Do SQL ao plano: reescrever antes de escolher");
        System.out.println("SELECT p.id, c.cidade FROM pedidos p JOIN clientes c ON c.id = p.cliente_id");
        System.out.println(" WHERE c.estado = 'AC' AND p.valor > 1000");
        System.out.println("   AND EXISTS (SELECT 1 FROM itens i WHERE i.pedido_id = p.id AND i.produto_id = 0)");
        System.out.println("(sem índice em itens: cada execução da subconsulta lê a tabela inteira)");
        int nItens = d.itemPedido.length, itPages = Data.pages(nItens, Data.ROWS_ITEM);
        boolean[] has7 = new boolean[Data.PEDIDOS];
        int itens7 = 0;
        for (int i = 0; i < nItens; i++) if (d.itemProduto[i] == 0) { has7[d.itemPedido[i]] = true; itens7++; }
        int kc = 0, kp = 0, k = 0, fin = 0;
        for (int c = 0; c < Data.CLIENTES; c++) if (d.cliEstado[c] == Data.AC) kc++;
        for (int p = 0; p < Data.PEDIDOS; p++) {
            if (d.pedValor[p] <= 1000) continue;
            kp++;
            if (d.cliEstado[d.pedCliente[p]] != Data.AC) continue;
            k++;
            if (has7[p]) fin++;
        }
        // A: junta tudo, filtra depois, subconsulta por linha
        Cost.Meter a = new Cost.Meter();
        Cost.seqScanExec(a, PED_PAGES, Data.PEDIDOS, 0);
        Cost.seqScanExec(a, CLI_PAGES, Data.CLIENTES, 0);
        a.ops += Data.CLIENTES + Data.PEDIDOS;
        a.tup += Data.PEDIDOS;
        a.ops += 2L * Data.PEDIDOS;
        Cost.Meter aJoin = copy(a);
        subqueryPerRow(a, k, itPages, nItens);
        // B: empurra os filtros para baixo do join, subconsulta ainda por linha
        Cost.Meter b = new Cost.Meter();
        Cost.seqScanExec(b, PED_PAGES, Data.PEDIDOS, 1);
        Cost.seqScanExec(b, CLI_PAGES, Data.CLIENTES, 1);
        b.ops += kc + kp;
        b.tup += k;
        Cost.Meter bJoin = copy(b);
        subqueryPerRow(b, k, itPages, nItens);
        // C: filtros empurrados + subconsulta virada semi-join (itens lidos uma vez)
        Cost.Meter c = copy(bJoin);
        Cost.seqScanExec(c, itPages, nItens, 1);
        c.ops += itens7 + k;
        c.tup += fin;
        System.out.println();
        System.out.println("plano                                    linhas que o join recebe   custo até o join   execuções da subconsulta   custo total");
        System.out.printf(BR, "A. como escrito (junta, depois filtra)   %,24d   %,16.0f   %,24d   %,11.0f%n", Data.PEDIDOS + Data.CLIENTES, aJoin.cost(), k, a.cost());
        System.out.printf(BR, "B. filtros empurrados (pushdown)         %,24d   %,16.0f   %,24d   %,11.0f%n", kp + kc, bJoin.cost(), k, b.cost());
        System.out.printf(BR, "C. pushdown + EXISTS vira semi-join      %,24d   %,16.0f   %,24d   %,11.0f%n", kp + kc, bJoin.cost(), 1, c.cost());
        System.out.println("Os três devolvem " + n0(fin) + " linhas. Até o join, B custa " + x1(aJoin.cost() / bJoin.cost())
                + " menos que A; no total, C custa " + x1(b.cost() / c.cost()) + " menos que B e " + x1(a.cost() / c.cost()) + " menos que A.");
        // EXPLAIN ANALYZE do plano C
        double eP = sValor.gt(1000) * Data.PEDIDOS;
        double eC = sEstado.eq(Data.AC) * Data.CLIENTES;
        double eJ = eP * eC / Math.max(sPedCli.ndistinct, Data.CLIENTES);
        double eI = sProduto.eq(0) * nItens;
        double eS = eJ * Math.min(1, eI / Data.PEDIDOS);
        System.out.println();
        System.out.println("EXPLAIN ANALYZE do plano C (linhas estimadas × reais):");
        System.out.printf(BR, "Hash Semi Join                       est. %,8.0f   reais %,8d%n", Math.max(1, eS), fin);
        System.out.printf(BR, "  -> Hash Join (p.cliente_id = c.id)  est. %,8.0f   reais %,8d%n", eJ, k);
        System.out.printf(BR, "       -> Seq Scan pedidos  valor > 1000      est. %,8.0f   reais %,8d%n", eP, kp);
        System.out.printf(BR, "       -> Hash  Seq Scan clientes  estado = 'AC'  est. %,8.0f   reais %,8d%n", eC, kc);
        System.out.printf(BR, "  -> Hash  Seq Scan itens  produto_id = 0       est. %,8.0f   reais %,8d%n", eI, itens7);
    }

    static void subqueryPerRow(Cost.Meter m, int times, int pages, int rows) {
        m.seq += (long) times * pages;
        m.tup += (long) times * rows;
        m.ops += 2L * times * rows;
    }

    static Cost.Meter copy(Cost.Meter m) {
        Cost.Meter c = new Cost.Meter();
        c.seq = m.seq; c.rand = m.rand; c.tup = m.tup; c.idx = m.idx; c.ops = m.ops;
        return c;
    }

    // ------------------------------------------------------------------------------------------
    static void scenario2(Data d, Stats sValor, Stats sStatus, Stats sCidade, Stats sPedCli, Stats sEstado) {
        title("2. Estatísticas: de onde vem o número de linhas");
        System.out.println("ANALYZE com default_statistics_target = 100: amostra de 30.000 linhas, até 100 valores na MCV, histograma de 100 baldes.");
        System.out.println();
        System.out.println("coluna               distintos reais   distintos na amostra   ndistinct estimado   na MCV   corr. física");
        ndvRow("pedidos.status", d.pedStatus, Data.PEDIDOS, sStatus);
        ndvRow("pedidos.valor", d.pedValor, Data.PEDIDOS, sValor);
        ndvRow("pedidos.cliente_id", d.pedCliente, Data.PEDIDOS, sPedCli);
        ndvRow("clientes.estado", d.cliEstado, Data.CLIENTES, sEstado);
        ndvRow("clientes.cidade", d.cliCidade, Data.CLIENTES, sCidade);
        System.out.println();
        int campinas = d.ufFirstCity[Data.SP] + 1, rara = d.ufFirstCity[Data.AC] + 28;
        System.out.println("predicado                         reais   sem estatística   uniforme (min/max/ndv)   MCV + histograma");
        int N = Data.PEDIDOS;
        selRow("status = 'estorno'", count(d.pedStatus, N, v -> v == Data.ESTORNO), N, Stats.DEFAULT_EQ, sStatus.uniformEq(), sStatus.eq(Data.ESTORNO));
        selRow("status = 'pendente'", count(d.pedStatus, N, v -> v == Data.PENDENTE), N, Stats.DEFAULT_EQ, sStatus.uniformEq(), sStatus.eq(Data.PENDENTE));
        selRow("valor > 5000", count(d.pedValor, N, v -> v > 5000), N, Stats.DEFAULT_INEQ, 1 - sValor.uniformLt(5001), sValor.gt(5000));
        selRow("valor < 50", count(d.pedValor, N, v -> v < 50), N, Stats.DEFAULT_INEQ, sValor.uniformLt(50), sValor.lt(50));
        selRow("valor BETWEEN 100 AND 120", count(d.pedValor, N, v -> v >= 100 && v <= 120), N, Stats.DEFAULT_RANGE,
                sValor.uniformLt(121) - sValor.uniformLt(100), sValor.lt(121) - sValor.lt(100));
        int C = Data.CLIENTES;
        selRow("cidade = 'Campinas'", count(d.cliCidade, C, v -> v == campinas), C, Stats.DEFAULT_EQ, sCidade.uniformEq(), sCidade.eq(campinas));
        selRow("cidade = '" + d.cityName(rara) + "'", count(d.cliCidade, C, v -> v == rara), C, Stats.DEFAULT_EQ, sCidade.uniformEq(), sCidade.eq(rara));
        System.out.println("(entre parênteses, o q-error: max(estimado/real, real/estimado); 1,0 é acerto exato)");
    }

    interface IntPred {
        boolean test(int v);
    }

    static int count(int[] col, int n, IntPred p) {
        int c = 0;
        for (int i = 0; i < n; i++) if (p.test(col[i])) c++;
        return c;
    }

    static void ndvRow(String name, int[] col, int n, Stats s) {
        boolean[] seen = new boolean[1 << 20];
        int distinct = 0;
        for (int i = 0; i < n; i++) if (!seen[col[i]]) { seen[col[i]] = true; distinct++; }
        System.out.printf(BR, "%-20s %,15d   %,20d   %,18.0f   %6d   %12.4f%n", name, distinct, s.sampleDistinct, s.ndistinct, s.mcv.length, s.corr);
    }

    static void selRow(String pred, int real, int n, double s0, double s1, double s2) {
        System.out.printf(BR, "%-28s %,9d   %s   %s   %s%n", pred, real, est(s0 * n, real, 15), est(s1 * n, real, 22), est(s2 * n, real, 16));
    }

    static String est(double e, double real, int width) {
        String s = String.format(BR, "%,.0f (%s)", e, qerr(e, real));
        return " ".repeat(Math.max(0, width - s.length())) + s;
    }

    static String qerr(double e, double r) {
        double a = Math.max(1, e), b = Math.max(1, r);
        return String.format(BR, "%,.1f", Math.max(a / b, b / a));
    }

    // ------------------------------------------------------------------------------------------
    static final double[] SELS = {0.0001, 0.001, 0.005, 0.01, 0.02, 0.05, 0.1, 0.2, 0.5};

    static void scenario3(Index ixValor, Index ixDia, Stats sValor, Stats sDia) {
        title("3. Seq scan × index scan: o ponto de virada");
        int N = Data.PEDIDOS, leaf = ixValor.leafPages();
        double seqEst = Cost.seqScan(PED_PAGES, N, 1);
        Cost.Meter ms = new Cost.Meter();
        Cost.seqScanExec(ms, PED_PAGES, N, 1);
        System.out.println("pedidos: " + n0(N) + " linhas em " + n0(PED_PAGES) + " páginas; índices com " + n0(leaf)
                + " folhas. Correlação física: valor " + c4(sValor.corr) + ", dia " + c4(sDia.corr) + ".");
        System.out.println("Seq scan: estimado " + n0(seqEst) + ", medido " + n0(ms.cost()) + " (lê as 10.000 páginas, qualquer que seja o filtro).");
        System.out.println();
        System.out.println("Estimado pelo planejador (random_page_cost = 4):");
        System.out.println("  fração      linhas   index valor   bitmap valor   index dia   index-only valor");
        for (double s : SELS) {
            System.out.printf(BR, "  %7s  %,9d   %,11.0f   %,12.0f   %,9.0f   %,16.0f%n", pct(s, 2), Math.round(s * N),
                    Cost.indexScan(s, N, PED_PAGES, leaf, sValor.corr, Cost.RPC), Cost.bitmapScan(s, N, PED_PAGES, leaf, Cost.RPC),
                    Cost.indexScan(s, N, PED_PAGES, leaf, sDia.corr, Cost.RPC), Cost.indexOnly(s, N, leaf, Cost.RPC));
        }
        System.out.println();
        System.out.println("Medido pelo executor (páginas e tuplas contadas):");
        System.out.println("  fração      linhas   index valor   bitmap valor   index dia   index-only valor   páginas aleatórias (index valor)");
        for (double s : SELS) {
            int k = (int) Math.round(s * N);
            Cost.Meter iv = new Cost.Meter(), bv = new Cost.Meter(), id = new Cost.Meter(), io = new Cost.Meter();
            Cost.indexScanExec(iv, ixValor, 0, k);
            Cost.bitmapScanExec(bv, ixValor, 0, k, PED_PAGES);
            Cost.indexScanExec(id, ixDia, N - k, N);
            Cost.indexOnlyExec(io, ixValor, 0, k);
            System.out.printf(BR, "  %7s  %,9d   %,11.0f   %,12.0f   %,9.0f   %,16.0f   %,10d%n", pct(s, 2), k,
                    iv.cost(), bv.cost(), id.cost(), io.cost(), iv.rand);
        }
        // pontos de virada numa grade fina
        int G = 400;
        double estIv = -1, estBv = -1, estId = -1, medIv = -1, medBv = -1, medId = -1;
        for (int j = 0; j <= G; j++) {
            int k = (int) Math.max(1, Math.round(N * Math.pow(10, -5.7 + 5.7 * j / G)));
            double s = k / (double) N;
            if (estIv < 0 && Cost.indexScan(s, N, PED_PAGES, leaf, sValor.corr, Cost.RPC) > seqEst) estIv = s;
            if (estBv < 0 && Cost.bitmapScan(s, N, PED_PAGES, leaf, Cost.RPC) > seqEst) estBv = s;
            if (estId < 0 && Cost.indexScan(s, N, PED_PAGES, leaf, sDia.corr, Cost.RPC) > seqEst) estId = s;
            if (medIv < 0) { Cost.Meter m = new Cost.Meter(); Cost.indexScanExec(m, ixValor, 0, k); if (m.cost() > ms.cost()) medIv = s; }
            if (medBv < 0) { Cost.Meter m = new Cost.Meter(); Cost.bitmapScanExec(m, ixValor, 0, k, PED_PAGES); if (m.cost() > ms.cost()) medBv = s; }
            if (medId < 0) { Cost.Meter m = new Cost.Meter(); Cost.indexScanExec(m, ixDia, N - k, N); if (m.cost() > ms.cost()) medId = s; }
        }
        System.out.println();
        System.out.println("A partir de que fração o seq scan fica mais barato:");
        System.out.println("  index scan em valor (aleatório):     estimado " + turn(estIv) + "   medido " + turn(medIv));
        System.out.println("  bitmap scan em valor:                estimado " + turn(estBv) + "   medido " + turn(medBv));
        System.out.println("  index scan em dia (correlacionado):  estimado " + turn(estId) + "   medido " + turn(medId));
    }

    static String turn(double s) {
        return s < 0 ? "nunca (até 100%)" : pct(s, 2);
    }

    // ------------------------------------------------------------------------------------------
    static final int[] OUTERS = {1, 10, 100, 1_000, 10_000, 100_000, 500_000};
    static final String[] JOINS = {"nested loop", "NL com índice", "hash join", "merge join"};

    static void scenario4(Data d, Index ixCliId) {
        title("4. Algoritmos de join: quem ganha depende do tamanho");
        System.out.println("pedidos (as N primeiras linhas, já em memória) ⋈ clientes ON c.id = p.cliente_id; índice em clientes(id).");
        System.out.println("Custo só do join, medido pelo executor. Toda linha de pedidos casa com exatamente um cliente.");
        System.out.println();
        System.out.println("     N de fora     nested loop   NL com índice     hash join    merge join   vencedor");
        double[][] cost = new double[OUTERS.length][];
        for (int r = 0; r < OUTERS.length; r++) {
            cost[r] = joinCosts(d, ixCliId, 0, OUTERS[r]);
            int w = argmin(cost[r]);
            System.out.printf(BR, "  %,12d   %,13.0f   %,13.0f   %,11.0f   %,11.0f   %s%n", OUTERS[r], cost[r][0], cost[r][1], cost[r][2], cost[r][3], JOINS[w]);
        }
        System.out.println();
        int w = argmin(cost[2]);
        System.out.println("O planejador estimou 100 linhas e escolheu " + JOINS[w] + ". Se vierem mais:");
        for (int r : new int[]{3, 5}) {
            int best = argmin(cost[r]);
            System.out.printf(BR, "  %,7d linhas (%s): %s custa %,.0f; o melhor (%s) custa %,.0f → %s mais caro%n", OUTERS[r],
                    r == 3 ? "10×" : "1000×", JOINS[w], cost[r][w], JOINS[best], cost[r][best], x1(cost[r][w] / cost[r][best]));
        }
    }

    /** Custos medidos dos quatro joins para as linhas de fora [from, to) de pedidos. */
    static double[] joinCosts(Data d, Index ixCliId, int from, int to) {
        int n = to - from;
        Cost.Meter nl = new Cost.Meter();
        nl.seq = (long) n * CLI_PAGES;
        nl.tup = (long) n * Data.CLIENTES;
        nl.ops = (long) n * Data.CLIENTES;
        Cost.Meter inl = new Cost.Meter();
        Cost.Stream leaf = new Cost.Stream(inl), heap = new Cost.Stream(inl);
        long out = 0;
        for (int p = from; p < to; p++) {
            int pos = ixCliId.lower(d.pedCliente[p]);
            leaf.read(pos / Index.PER_LEAF);
            heap.read(ixCliId.row(pos) / Data.ROWS_CLI);
            inl.idx++;
            inl.ops++;
            inl.tup++;
            if (ixCliId.key(pos) == d.pedCliente[p]) out++;
        }
        Cost.Meter hj = new Cost.Meter();
        hashJoinExec(hj, n, out);
        Cost.Meter mj = new Cost.Meter();
        int[] keys = new int[n];
        for (int i = 0; i < n; i++) keys[i] = d.pedCliente[from + i];
        java.util.Arrays.sort(keys);
        if (n >= 2) mj.ops += 2L * n * (32 - Integer.numberOfLeadingZeros(n - 1));
        if (n > Cost.WORK_MEM_ROWS) mj.seq += 2L * Data.pages(n * 40, 8192);
        mj.seq += CLI_PAGES;
        mj.tup += Data.CLIENTES;
        long matched = 0;
        int c = 0;
        for (int i = 0; i < n; i++) {           // merge: clientes já sai em ordem de id
            while (c < Data.CLIENTES && c < keys[i]) c++;
            if (c == keys[i]) matched++;
        }
        mj.ops += n + Data.CLIENTES;
        mj.tup += matched;
        return new double[]{nl.cost(), inl.cost(), hj.cost(), mj.cost()};
    }

    static void hashJoinExec(Cost.Meter m, int outer, long out) {
        m.seq += CLI_PAGES;
        m.tup += Data.CLIENTES;
        m.ops += Data.CLIENTES + outer;
        m.tup += out;
        int build = Math.min(outer, Data.CLIENTES);
        if (build > Cost.WORK_MEM_ROWS) m.seq += 2L * (Data.pages(outer * 40, 8192) + CLI_PAGES);
    }

    static int argmin(double[] a) {
        int b = 0;
        for (int i = 1; i < a.length; i++) if (a[i] < a[b]) b = i;
        return b;
    }

    // ------------------------------------------------------------------------------------------
    static void scenario5() {
        title("5. Ordem dos joins: o espaço de busca");
        JoinOrder j = new JoinOrder();
        System.out.println("Consulta com 6 tabelas em cadeia: cidades – clientes – pedidos – itens – produtos – categorias,");
        System.out.println("com filtros cidades.estado = 'AC', pedidos.dia >= 335 e categorias.nome = 'Livros'.");
        System.out.println("Custo C_out = soma das linhas de todos os resultados intermediários (estimadas pelo catálogo).");
        System.out.println();
        System.out.println("tabela        linhas   depois do filtro");
        for (int r = 0; r < JoinOrder.N; r++) System.out.printf(BR, "%-10s %,10.0f   %,14.0f%n", JoinOrder.NAME[r], JoinOrder.SIZE[r], j.card[1 << r]);
        int[] perm = {0, 1, 2, 3, 4, 5};
        int valid = 0;
        double worst = -1, best = Double.POSITIVE_INFINITY;
        int[] worstOrder = null, bestOrder = null;
        int total = 0;
        do {
            total++;
            double c = j.leftDeep(perm);
            if (Double.isNaN(c)) continue;
            valid++;
            if (c > worst) { worst = c; worstOrder = perm.clone(); }
            if (c < best) { best = c; bestOrder = perm.clone(); }
        } while (nextPerm(perm));
        int[] g = j.greedy();
        System.out.println();
        System.out.println("estratégia                          C_out estimado   × ótimo   ordem / árvore");
        double opt = j.bestBushy[JoinOrder.FULL];
        planRow("como escrito no FROM", j.leftDeep(JoinOrder.WRITTEN), opt, JoinOrder.names(JoinOrder.WRITTEN));
        planRow("pior ordem left-deep válida", worst, opt, JoinOrder.names(worstOrder));
        planRow("guloso (menor resultado a cada passo)", j.leftDeep(g), opt, JoinOrder.names(g));
        planRow("programação dinâmica, left-deep", j.bestLeft[JoinOrder.FULL], opt, JoinOrder.names(bestOrder) + " (System R)");
        planRow("programação dinâmica, bushy", opt, opt, j.bushyTree(JoinOrder.FULL));
        System.out.println();
        System.out.println("Resultado final estimado: " + n0(j.card[JoinOrder.FULL]) + " linhas.");
        System.out.println("Ordens left-deep: " + n0(total) + " no total, " + n0(valid) + " sem produto cartesiano.");
        System.out.println("A programação dinâmica visitou " + j.connectedSubsets + " subconjuntos ligados, " + j.leftPairs
                + " extensões left-deep e " + j.bushyPairs + " pares bushy.");
        System.out.println();
        System.out.println("Crescimento com n tabelas (contagem de árvores × subproblemas da programação dinâmica):");
        System.out.println("   n                 ordens left-deep (n!)           árvores bushy   subconjuntos DP: cadeia   estrela   clique");
        for (int n : new int[]{4, 6, 8, 10, 12, 15}) {
            BigInteger fact = fact(n), bushy = fact(2 * n - 2).divide(fact(n - 1));
            long chain = (long) n * (n + 1) / 2, star = (1L << (n - 1)) + n - 1, clique = (1L << n) - 1;
            System.out.printf(BR, "  %2d   %,34d   %,28d   %,9d   %,7d   %,6d%n", n, fact, bushy, chain, star, clique);
        }
    }

    static void planRow(String name, double c, double opt, String detail) {
        System.out.printf(BR, "%-36s %,14.0f   %7s   %s%n", name, c, x1(c / opt), detail);
    }

    static boolean nextPerm(int[] a) {
        int i = a.length - 2;
        while (i >= 0 && a[i] >= a[i + 1]) i--;
        if (i < 0) return false;
        int j = a.length - 1;
        while (a[j] <= a[i]) j--;
        int t = a[i]; a[i] = a[j]; a[j] = t;
        for (int l = i + 1, r = a.length - 1; l < r; l++, r--) { t = a[l]; a[l] = a[r]; a[r] = t; }
        return true;
    }

    static BigInteger fact(int n) {
        BigInteger f = BigInteger.ONE;
        for (int i = 2; i <= n; i++) f = f.multiply(BigInteger.valueOf(i));
        return f;
    }

    // ------------------------------------------------------------------------------------------
    static void scenario6(Data d, Stats sEstado, Stats sCidade, Stats sStatus, Stats sDia, Stats sPedCli, Stats sItemPed) {
        title("6. Colunas correlacionadas: a independência erra, e o erro sobe pelos joins");
        // grau de dependência funcional cidade → estado, numa amostra de 30.000 clientes
        int[] smp = Stats.sample(Data.CLIENTES, 30_000, 909);
        int[][] byCity = new int[Data.CIDADES][Data.UF.length];
        for (int r : smp) byCity[d.cliCidade[r]][d.cliEstado[r]]++;
        long agree = 0;
        for (int[] row : byCity) { int mx = 0; for (int v : row) mx = Math.max(mx, v); agree += mx; }
        double deg = agree / (double) smp.length;
        System.out.println("CREATE STATISTICS (dependencies) ON cidade, estado: grau cidade → estado = " + c4(deg) + " na amostra.");
        System.out.println();
        System.out.println("predicado em clientes                     reais   independência   com dependência");
        int sp = d.ufFirstCity[Data.SP], camp = sp + 1, rb = d.ufFirstCity[Data.AC];
        corrRow(d, "cidade = 'Campinas' AND estado = 'SP'", camp, Data.SP, sCidade, sEstado, deg);
        corrRow(d, "cidade = 'Rio Branco' AND estado = 'AC'", rb, Data.AC, sCidade, sEstado, deg);
        corrRow(d, "cidade = 'Campinas' AND estado = 'RJ'", camp, Data.RJ, sCidade, sEstado, deg);
        int N = Data.PEDIDOS;
        int realP = 0;
        for (int p = 0; p < N; p++) if (d.pedStatus[p] == Data.PENDENTE && d.pedDia[p] >= 335) realP++;
        double estP = sStatus.eq(Data.PENDENTE) * sDia.ge(335) * N;
        System.out.println();
        System.out.printf(BR, "pedidos: status = 'pendente' AND dia >= 335   reais %,d   independência %s%n", realP, est(estP, realP, 0));
        // propagação: clientes (São Paulo, SP) ⋈ pedidos (pendente, recentes) ⋈ itens
        boolean[] selC = new boolean[Data.CLIENTES];
        int r1 = 0;
        for (int c = 0; c < Data.CLIENTES; c++) if (d.cliCidade[c] == sp && d.cliEstado[c] == Data.SP) { selC[c] = true; r1++; }
        boolean[] selP = new boolean[N];
        int r2 = 0;
        for (int p = 0; p < N; p++) {
            if (d.pedStatus[p] == Data.PENDENTE && d.pedDia[p] >= 335 && selC[d.pedCliente[p]]) { selP[p] = true; r2++; }
        }
        int r3 = 0;
        for (int i = 0; i < d.itemPedido.length; i++) if (selP[d.itemPedido[i]]) r3++;
        double c1 = sCidade.eq(sp) * sEstado.eq(Data.SP) * Data.CLIENTES;
        double c1dep = sCidade.eq(sp) * (deg + (1 - deg) * sEstado.eq(Data.SP)) * Data.CLIENTES;
        double j2 = c1 * estP / Math.max(Data.CLIENTES, sPedCli.ndistinct);
        double j2dep = c1dep * estP / Math.max(Data.CLIENTES, sPedCli.ndistinct);
        double j3 = j2 * d.itemPedido.length / Math.max(N, sItemPed.ndistinct);
        double j3dep = j2dep * d.itemPedido.length / Math.max(N, sItemPed.ndistinct);
        System.out.println();
        System.out.println("clientes (cidade = 'São Paulo' AND estado = 'SP') ⋈ pedidos (pendente, dia >= 335) ⋈ itens:");
        System.out.println("nível                         reais   independência   com dependência em clientes");
        System.out.printf(BR, "clientes filtrados       %,10d   %s   %s%n", r1, est(c1, r1, 13), est(c1dep, r1, 27));
        System.out.printf(BR, "  ⋈ pedidos filtrados    %,10d   %s   %s%n", r2, est(j2, r2, 13), est(j2dep, r2, 27));
        System.out.printf(BR, "    ⋈ itens              %,10d   %s   %s%n", r3, est(j3, r3, 13), est(j3dep, r3, 27));
    }

    static void corrRow(Data d, String pred, int city, int uf, Stats sCidade, Stats sEstado, double deg) {
        int real = 0;
        for (int c = 0; c < Data.CLIENTES; c++) if (d.cliCidade[c] == city && d.cliEstado[c] == uf) real++;
        double ind = sCidade.eq(city) * sEstado.eq(uf) * Data.CLIENTES;
        double dep = sCidade.eq(city) * (deg + (1 - deg) * sEstado.eq(uf)) * Data.CLIENTES;
        System.out.printf(BR, "%-40s %,6d   %s   %s%n", pred, real, est(ind, real, 13), est(dep, real, 15));
    }

    // ------------------------------------------------------------------------------------------
    static void scenario7(Data d, Index ixCliId, Index ixDia) {
        title("7. Estatística velha: o mês que o planejador não viu");
        int N = Data.PEDIDOS, n0 = ixDia.lower(335), k = N - n0;
        Stats stale = Stats.analyze(d.pedDia, n0, 100, 910);
        Stats fresh = Stats.analyze(d.pedDia, N, 100, 911);
        double threshold = 50 + 0.1 * n0;
        System.out.println("O último ANALYZE rodou com " + n0(n0) + " pedidos (dia 0 a " + stale.max + "). Depois entraram " + n0(k)
                + " pedidos dos dias 335 a 364.");
        System.out.println("Autovacuum só reanalisa após 50 + 10% × " + n0(n0) + " = " + n0(threshold) + " linhas alteradas: "
                + (k > threshold ? "já teria rodado." : "ainda não rodou."));
        System.out.println();
        System.out.println("SELECT ... FROM pedidos p JOIN clientes c ON c.id = p.cliente_id WHERE p.dia >= 335");
        double[] real = joinCosts(d, ixCliId, n0, N);
        for (Stats s : new Stats[]{stale, fresh}) {
            double e = Math.max(1, Math.round(s.ge(335) * (s == stale ? n0 : N)));
            double nl = Cost.indexNestedLoop(e), hj = Cost.hashJoin(e, CLI_PAGES, Data.CLIENTES, e);
            int chosen = nl < hj ? 1 : 2;
            System.out.printf(BR, "%s: estima %,.0f linha(s) → NL com índice %,.0f × hash %,.0f (estimados) → escolhe %s, que custa %,.0f medido%n",
                    s == stale ? "estatística velha" : "depois do ANALYZE", e, nl, hj, JOINS[chosen], real[chosen]);
        }
        System.out.printf(BR, "Reais: %,d linhas. NL com índice medido %,.0f, hash join medido %,.0f → o plano velho custa %s mais.%n",
                k, real[1], real[2], x1(real[1] / real[2]));
    }

    // ------------------------------------------------------------------------------------------
    static final int[] PARAMS = {5000, 2000, 500, 50};
    static final double[] MIX = {0.50, 0.25, 0.15, 0.10};
    static final String[] SCANS = {"seq scan", "index scan", "bitmap scan"};

    static void scenario8(Index ixValor, Stats sValor) {
        title("8. Prepared statement: plano genérico, custom e parameter sniffing");
        System.out.println("PREPARE q(int) AS SELECT * FROM pedidos WHERE valor > $1;  1.000 execuções com $1 sorteado:");
        int N = Data.PEDIDOS, leaf = ixValor.leafPages();
        double[][] med = new double[PARAMS.length][3];
        int[] custom = new int[PARAMS.length];
        double[] customEst = new double[PARAMS.length];
        System.out.println();
        System.out.println("  $1     peso     reais   estimadas   seq scan   index scan   bitmap scan   plano custom");
        for (int i = 0; i < PARAMS.length; i++) {
            int from = ixValor.lower(PARAMS[i] + 1);
            Cost.Meter a = new Cost.Meter(), b = new Cost.Meter(), c = new Cost.Meter();
            Cost.seqScanExec(a, PED_PAGES, N, 1);
            Cost.indexScanExec(b, ixValor, from, N);
            Cost.bitmapScanExec(c, ixValor, from, N, PED_PAGES);
            med[i] = new double[]{a.cost(), b.cost(), c.cost()};
            double s = sValor.gt(PARAMS[i]);
            double[] est = scanEst(s, leaf, sValor.corr);
            custom[i] = argmin(est);
            customEst[i] = est[custom[i]] + Cost.PLANNING;
            System.out.printf(BR, "%5d   %5s   %,7d   %,9.0f   %,8.0f   %,10.0f   %,11.0f   %s%n", PARAMS[i], pct(MIX[i], 0), N - from, s * N,
                    med[i][0], med[i][1], med[i][2], SCANS[custom[i]]);
        }
        double[] gEst = scanEst(Stats.DEFAULT_INEQ, leaf, sValor.corr);
        int generic = argmin(gEst);
        System.out.println("Plano genérico do Postgres (sem o valor, seletividade padrão 1/3): " + SCANS[generic] + ", custo estimado " + n0(gEst[generic]) + ".");
        Rng rng = new Rng(912);
        int[] seq = new int[1000];
        int[] hits = new int[PARAMS.length];
        for (int t = 0; t < seq.length; t++) {
            double u = rng.unit(), acc = 0;
            int v = PARAMS.length - 1;
            for (int i = 0; i < PARAMS.length; i++) { acc += MIX[i]; if (u < acc) { v = i; break; } }
            seq[t] = v;
            hits[v]++;
        }
        System.out.println("Sorteio: " + hits[0] + " × 5000, " + hits[1] + " × 2000, " + hits[2] + " × 500, " + hits[3] + " × 50; a 1ª execução usa $1 = " + PARAMS[seq[0]] + ".");
        double allCustom = 0;
        for (int v : seq) allCustom += Cost.PLANNING + med[v][custom[v]];
        double sniffRare = Cost.PLANNING, sniffCommon = Cost.PLANNING, forceGeneric = Cost.PLANNING;
        for (int v : seq) {
            sniffRare += med[v][custom[0]];
            sniffCommon += med[v][custom[3]];
            forceGeneric += med[v][generic];
        }
        // plan_cache_mode = auto: 5 custom; depois, genérico se o custo estimado dele for menor que a média dos custom
        double auto = 0, sumCustomEst = 0;
        int customs = 0, genericRuns = 0;
        for (int t = 0; t < seq.length; t++) {
            int v = seq[t];
            boolean useCustom = customs < 5 || gEst[generic] >= sumCustomEst / customs;
            if (useCustom) {
                auto += Cost.PLANNING + med[v][custom[v]];
                sumCustomEst += customEst[v];
                customs++;
            } else {
                auto += med[v][generic];
                genericRuns++;
            }
        }
        System.out.println();
        System.out.println("estratégia                                               custo medido (1.000 exec.)   × custom");
        cacheRow("custom a cada execução (planeja sempre)", allCustom, allCustom);
        cacheRow("plan_cache_mode = auto (" + genericRuns + " genéricas)", auto, allCustom);
        cacheRow("force_generic_plan (seletividade padrão)", forceGeneric, allCustom);
        cacheRow("sniffing: plano do 1º valor = 5000 (" + SCANS[custom[0]] + ")", sniffRare, allCustom);
        cacheRow("sniffing: plano do 1º valor = 50 (" + SCANS[custom[3]] + ")", sniffCommon, allCustom);
        // um otimizador sem bitmap heap scan (o SQL Server, por exemplo, faz key lookup linha a linha)
        double[] e0 = scanEst(sValor.gt(PARAMS[0]), leaf, sValor.corr);
        int noBitmap = e0[1] < e0[0] ? 1 : 0;
        double sniffNoBitmap = Cost.PLANNING;
        for (int v : seq) sniffNoBitmap += med[v][noBitmap];
        cacheRow("sem bitmap scan: plano do 1º valor = 5000 (" + SCANS[noBitmap] + ")", sniffNoBitmap, allCustom);
    }

    static double[] scanEst(double s, int leaf, double corr) {
        return new double[]{Cost.seqScan(PED_PAGES, Data.PEDIDOS, 1), Cost.indexScan(s, Data.PEDIDOS, PED_PAGES, leaf, corr, Cost.RPC),
                Cost.bitmapScan(s, Data.PEDIDOS, PED_PAGES, leaf, Cost.RPC)};
    }

    static void cacheRow(String name, double c, double base) {
        System.out.printf(BR, "%-56s %,24.0f   %7s%n", name, c, x1(c / base));
    }

    // ------------------------------------------------------------------------------------------
    static String n0(double x) {
        return String.format(BR, "%,.0f", x);
    }

    static String x1(double x) {
        return String.format(BR, "%,.1f×", x);
    }

    static String c4(double x) {
        return String.format(BR, "%.4f", x);
    }

    static String pct(double x, int dec) {
        return String.format(BR, "%." + dec + "f%%", x * 100);
    }
}
