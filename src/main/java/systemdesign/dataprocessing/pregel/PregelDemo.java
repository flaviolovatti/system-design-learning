package systemdesign.dataprocessing.pregel;

import static systemdesign.common.Console.title;

import java.util.Arrays;
import java.util.Locale;

/**
 * Processamento de grafos no estilo Pregel: "pense como um vértice", superpassos com barreira,
 * PageRank, combiners, agregadores, particionamento, Pregel × MapReduce iterativo, checkpoints
 * e síncrono × Gauss-Seidel × delta. Tudo em memória, com grafo sintético de semente fixa.
 */
public final class PregelDemo {

    static final int N = 20_000;
    static final int W = 8;

    private PregelDemo() {
    }

    static final Locale BR = Locale.forLanguageTag("pt-BR");

    static String f(String fmt, Object... a) {
        return String.format(BR, fmt, a);
    }

    static String n0(long x) {
        return String.format(BR, "%,d", x);
    }

    static String pct(double x) {
        return f("%.1f%%", x * 100);
    }

    public static void main(String[] args) {
        Graph small = Graph.small();
        Graph web = Graph.web(91, N);
        scenario1(small);
        scenario2(web);
        scenario3(web);
        scenario4(web);
        scenario5(web);
        double[] fr = scenario6(web);
        scenario7(web, fr);
        scenario8(web);
    }

    // ------------------------------------------------------------------ 1
    static void scenario1(Graph g) {
        title("1. Pense como um vértice: 10 vértices, 2 workers, superpasso a superpasso");
        int[] byHash = new int[g.n];
        for (int v = 0; v < g.n; v++) byHash[v] = v % 2;
        System.out.println("Grafo: A→B(4) A→C(1) C→B(2) B→D(5) C→D(8) D→E(3) E→F(1) F→D(2) D→J(2) E→J(6) G→H(1) H→I(2) I→G(1)");
        System.out.println("Workers por id % 2: w0 = A C E G I, w1 = B D F H J. Mensagem para outro worker = remota.");
        Graph und = g.symmetric();
        trace("Componentes conexos (menor rótulo, grafo não dirigido)", und, byHash, new Algorithms.Components(), 50, false);
        trace("Menor caminho a partir de A (pesos)", g, byHash, new Algorithms.Sssp(0), 50, false);
        trace("PageRank (d = 0,85, dangling redistribuído, para quando o erro L1 < 0,001)", g, byHash,
            new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 1e-3, 50), 60, true);
        int[] byRange = new int[g.n];
        for (int v = 0; v < g.n; v++) byRange[v] = v < 5 ? 0 : 1;
        System.out.println();
        System.out.println("Mesmos algoritmos com workers por intervalo (w0 = A–E, w1 = F–J): totais");
        summary("componentes", und, byHash, byRange, new Algorithms.Components(), new Algorithms.Components());
        summary("menor caminho", g, byHash, byRange, new Algorithms.Sssp(0), new Algorithms.Sssp(0));
        summary("PageRank", g, byHash, byRange,
            new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 1e-3, 50),
            new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 1e-3, 50));
    }

    static void summary(String name, Graph g, int[] a, int[] b, Pregel.Program pa, Pregel.Program pb) {
        Pregel x = new Pregel(g, a, 2, pa).run(60);
        Pregel y = new Pregel(g, b, 2, pb).run(60);
        System.out.println(f("  %-14s superpassos %d | mensagens %d | por id %% 2: %d remotas, com combiner %d e %d | por intervalo: %d remotas, com combiner %d e %d",
            name, x.steps.size(), x.totalRaw(), x.totalRawRemote(), x.totalComb(), x.totalCombRemote(),
            y.totalRawRemote(), y.totalComb(), y.totalCombRemote()));
    }

    static void trace(String name, Graph g, int[] part, Pregel.Program prog, int max, boolean decimals) {
        System.out.println();
        System.out.println(name);
        double[][] snap = new double[max + 1][];
        // roda um superpasso por vez para fotografar os valores depois de cada um
        Pregel.Program spy = new Pregel.Program() {
            public Pregel.Combine combine() { return prog.combine(); }
            public double init(Pregel q, int v) { return prog.init(q, v); }
            public void compute(Pregel q, int v, boolean h, double m) { prog.compute(q, v, h, m); }
            public boolean master(Pregel q) {
                snap[q.superstep - 1] = q.value.clone();
                return prog.master(q);
            }
        };
        Pregel p = new Pregel(g, part, 2, spy).run(max);
        for (Pregel.Step s : p.steps) {
            StringBuilder sb = new StringBuilder();
            double[] val = snap[s.superstep()];
            for (int v = 0; v < g.n; v++) {
                double x = val[v];
                String t = Double.isInfinite(x) ? "∞" : decimals ? f("%.3f", x)
                    : prog instanceof Algorithms.Components ? g.name((int) x) : f("%.0f", x);
                sb.append(' ').append(g.name(v)).append('=').append(t);
            }
            System.out.println(f("  s%-2d ativos %2d | msgs %2d (remotas %2d) | com combiner %2d (remotas %2d) |%s",
                s.superstep(), s.computed(), s.raw(), s.rawRemote(), s.comb(), s.combRemote(), sb));
        }
        System.out.println(f("  total: %d superpassos, %d mensagens, %d remotas; com combiner %d e %d",
            p.steps.size(), p.totalRaw(), p.totalRawRemote(), p.totalComb(), p.totalCombRemote()));
    }

    // ------------------------------------------------------------------ 2
    static void scenario2(Graph g) {
        title("2. PageRank num grafo tipo web: dangling, convergência e ranking");
        int dangling = 0;
        for (int v = 0; v < g.n; v++) if (g.outDeg(v) == 0) dangling++;
        int[] indeg = g.inDegree();
        int maxIn = 0, maxOut = 0;
        for (int v = 0; v < g.n; v++) {
            maxIn = Math.max(maxIn, indeg[v]);
            maxOut = Math.max(maxOut, g.outDeg(v));
        }
        System.out.println(f("Grafo: %s vértices, %s arestas (grau médio %.2f), %s sem link de saída (%s), maior grau de entrada %s, de saída %s",
            n0(g.n), n0(g.m()), (double) g.m() / g.n, n0(dangling), pct((double) dangling / g.n), n0(maxIn), n0(maxOut)));
        double[] ref = Algorithms.referencePageRank(g, Algorithms.Dangling.REDISTRIBUTE);
        int[] refTop = Algorithms.topK(ref, 10);
        System.out.println();
        System.out.println("Tratamento dos vértices sem saída (30 iterações, comparado com a referência exata redistribuída):");
        System.out.println(f("  %-34s %10s %14s %22s", "variante", "soma", "top 10 igual", "erro L1 após normalizar"));
        for (Algorithms.Dangling mode : Algorithms.Dangling.values()) {
            Algorithms.PageRank pr = new Algorithms.PageRank(mode, 0, 30);
            Pregel p = new Pregel(g, Pregel.hashPartition(g.n, W), W, pr).run(100);
            double s = Algorithms.sum(p.value);
            double[] norm = p.value.clone();
            for (int v = 0; v < g.n; v++) norm[v] /= s;
            int[] top = Algorithms.topK(p.value, 10);
            int same = 0;
            for (int i = 0; i < 10; i++) if (top[i] == refTop[i]) same++;
            String label = switch (mode) {
                case REDISTRIBUTE -> "redistribuir (agregador)";
                case IGNORE -> "ignorar (a massa vaza)";
                case SELF_LOOP -> "laço para si mesmo";
            };
            System.out.println(f("  %-34s %10.4f %11d/10 %22.2e", label, s, same, Algorithms.l1(norm, ref)));
        }
        double[] leak = Algorithms.referencePageRank(g, Algorithms.Dangling.IGNORE);
        double lo = Double.MAX_VALUE, hi = 0;
        for (int v = 0; v < g.n; v++) {
            double ratio = ref[v] / leak[v];
            lo = Math.min(lo, ratio);
            hi = Math.max(hi, ratio);
        }
        System.out.println(f("  referência redistribuída ÷ referência vazando: entre %.9f e %.9f em todos os vértices (proporcionais)", lo, hi));
        int[] selfTop = Algorithms.topK(Algorithms.referencePageRank(g, Algorithms.Dangling.SELF_LOOP), 10);
        int danglingInSelf = 0, danglingInRef = 0;
        for (int i = 0; i < 10; i++) {
            if (g.outDeg(selfTop[i]) == 0) danglingInSelf++;
            if (g.outDeg(refTop[i]) == 0) danglingInRef++;
        }
        System.out.println(f("  vértices sem saída no top 10: %d na referência, %d com laço para si mesmo", danglingInRef, danglingInSelf));

        System.out.println();
        System.out.println("Convergência (redistribuído): erro L1 entre iterações × erro real contra a referência");
        Algorithms.PageRank pr = new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 0, 60);
        double[] errAt = new double[61];
        int[] topSameAt = new int[61];
        pr.listener = (it, val) -> {
            errAt[it] = Algorithms.l1(val, ref);
            int[] t = Algorithms.topK(val, 10);
            int same = 0;
            for (int i = 0; i < 10; i++) if (t[i] == refTop[i]) same++;
            topSameAt[it] = same;
        };
        new Pregel(g, Pregel.hashPartition(g.n, W), W, pr).run(100);
        int stableFrom = 60;
        for (int it = 60; it >= 1 && topSameAt[it] == 10; it--) stableFrom = it;
        for (double tol : new double[]{1e-2, 1e-3, 1e-4, 1e-6}) {
            int it = 1;
            while (it < 60 && pr.deltas.get(it - 1) >= tol) it++;
            System.out.println(f("  para quando L1 entre iterações < %.0e: %2d iterações, erro real %.2e, top 10 igual em %d/10",
                tol, it, errAt[it], topSameAt[it]));
        }
        System.out.println(f("  30 iterações fixas (o artigo do Pregel): erro real %.2e", errAt[30]));
        System.out.println(f("  o top 10 fica idêntico ao da referência a partir da iteração %d", stableFrom));
        System.out.println("  série do erro L1 entre iterações (1..20): " + series(pr, 20));
        StringBuilder sb = new StringBuilder();
        int top1 = refTop[0];
        int fromTop1 = 0;
        for (int i = 0; i < 10; i++) {
            boolean linked = false;
            for (int k = g.off[top1]; k < g.off[top1 + 1]; k++) linked |= g.adj[k] == refTop[i];
            if (linked) fromTop1++;
            sb.append(i == 0 ? "" : ", ").append(refTop[i]).append(" (").append(indeg[refTop[i]]).append(linked ? " links de entrada, um do 1º" : " links de entrada").append(')');
        }
        System.out.println("  top 10 da referência: " + sb);
        System.out.println(f("  o 1º colocado (vértice %d) tem %d links de saída; %d dos outros 9 do top 10 recebem link dele",
            top1, g.outDeg(top1), fromTop1));
    }

    static String series(Algorithms.PageRank pr, int k) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < k && i < pr.deltas.size(); i++) sb.append(i == 0 ? "" : " ").append(f("%.2e", pr.deltas.get(i)));
        return sb.toString();
    }

    // ------------------------------------------------------------------ 3
    static void scenario3(Graph g) {
        title("3. Combiners: menos mensagens, e o hub que deixa de ser gargalo");
        int[] part = Pregel.hashPartition(g.n, W);
        Pregel p = new Pregel(g, part, W, new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 0, 3)).run(10);
        Pregel.Step s = p.steps.get(1);
        System.out.println(f("PageRank, %d workers por hash, um superpasso típico (todos os vértices ativos):", W));
        System.out.println(f("  sem combiner: %s mensagens, %s remotas (%s) = %s MB a 12 bytes cada",
            n0(s.raw()), n0(s.rawRemote()), pct((double) s.rawRemote() / s.raw()), f("%.2f", s.rawRemote() * 12 / 1e6)));
        System.out.println(f("  com combiner (soma): %s mensagens, %s remotas = %s MB (%s menos bytes na rede)",
            n0(s.comb()), n0(s.combRemote()), f("%.2f", s.combRemote() * 12 / 1e6), pct(1 - (double) s.combRemote() / s.rawRemote())));
        System.out.println(f("  tempo modelado do superpasso: %s ms sem combiner (mais lento: w%d), %s ms com combiner (média dos workers %s e %s ms)",
            f("%.2f", s.msNoComb()), s.slowestNoComb(), f("%.2f", s.msComb()), f("%.2f", s.avgMsNoComb()), f("%.2f", s.avgMsComb())));
        int[] indeg = g.inDegree();
        int hub = 0;
        for (int v = 0; v < g.n; v++) if (indeg[v] > indeg[hub]) hub = v;
        System.out.println(f("  hub de entrada (vértice %d): recebe %s mensagens sem combiner e no máximo %d com combiner (uma por worker)",
            hub, n0(indeg[hub]), W));

        Graph und = g.symmetric();
        Pregel cc = new Pregel(und, part, W, new Algorithms.Components()).run(500);
        System.out.println(f("Componentes conexos (combiner = mínimo): %s mensagens no total, %s com combiner (%s menos)",
            n0(cc.totalRaw()), n0(cc.totalComb()), pct(1 - (double) cc.totalComb() / cc.totalRaw())));
        System.out.println(f("Quanto mais workers, menos o combiner junta: PageRank, superpasso típico"));
        for (int w : new int[]{2, 8, 32}) {
            Pregel q = new Pregel(g, Pregel.hashPartition(g.n, w), w, new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 0, 3)).run(10);
            Pregel.Step t = q.steps.get(1);
            System.out.println(f("  %2d workers: remotas %s → %s com combiner (%s menos)",
                w, n0(t.rawRemote()), n0(t.combRemote()), pct(1 - (double) t.combRemote() / t.rawRemote())));
        }
    }

    // ------------------------------------------------------------------ 4
    static void scenario4(Graph web) {
        title("4. Quantos superpassos cada algoritmo leva: o diâmetro manda");
        int[] part = Pregel.hashPartition(web.n, W);
        Graph und = web.symmetric();
        Pregel cc = new Pregel(und, part, W, new Algorithms.Components()).run(1000);
        int comps = countDistinct(cc.value);
        Pregel sp = new Pregel(web, part, W, new Algorithms.Sssp(0)).run(1000);
        int reach = 0;
        for (double x : sp.value) if (!Double.isInfinite(x)) reach++;
        Algorithms.PageRank pr = new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 1e-4, 200);
        Pregel prp = new Pregel(web, part, W, pr).run(1000);
        System.out.println("Grafo tipo web (20.000 vértices):");
        System.out.println(f("  componentes conexos: %d superpassos, %s mensagens, %d componentes", cc.steps.size(), n0(cc.totalRaw()), comps));
        System.out.println(f("  menor caminho do vértice 0: %d superpassos, %s mensagens para %s vértices alcançados (%s arestas)",
            sp.steps.size(), n0(sp.totalRaw()), n0(reach), n0(web.m())));
        System.out.println(f("  PageRank até L1 < 1e-4: %d superpassos, %s mensagens", prp.steps.size(), n0(prp.totalRaw())));
        System.out.println("  vértices ativos por superpasso, componentes: " + actives(cc));
        System.out.println("  vértices ativos por superpasso, menor caminho: " + actives(sp));
        Graph grid = Graph.grid(100, 100);
        int[] gp = Pregel.hashPartition(grid.n, W);
        Pregel gcc = new Pregel(grid, gp, W, new Algorithms.Components()).run(1000);
        Pregel gsp = new Pregel(grid, gp, W, new Algorithms.Sssp(grid.n - 1)).run(1000);
        System.out.println("Grade 100 × 100 (10.000 vértices, diâmetro 198, como uma malha viária):");
        System.out.println(f("  componentes conexos: %d superpassos, %s mensagens", gcc.steps.size(), n0(gcc.totalRaw())));
        System.out.println(f("  menor caminho do canto: %d superpassos, %s mensagens", gsp.steps.size(), n0(gsp.totalRaw())));
        double barrier = gcc.steps.size() * Pregel.BARRIER_MS;
        double total = gcc.steps.stream().mapToDouble(Pregel.Step::msComb).sum();
        System.out.println(f("  tempo modelado dos componentes: %s ms, dos quais %s ms só de barreira (%s)",
            f("%.1f", total), f("%.1f", barrier), pct(barrier / total)));
        double webTotal = cc.steps.stream().mapToDouble(Pregel.Step::msComb).sum();
        System.out.println(f("  (no grafo web: %s ms, %s de barreira)", f("%.1f", webTotal), pct(cc.steps.size() * Pregel.BARRIER_MS / webTotal)));
    }

    // ------------------------------------------------------------------ 5
    static void scenario5(Graph web) {
        title("5. Particionamento: hash × intervalo × vertex-cut, e o worker que segura a barreira");
        System.out.println(f("PageRank, %d workers, um superpasso típico. Tempo = worker mais lento + barreira (2 barreiras no vertex-cut).", W));
        partitionTable("Grafo tipo web", web);
        Graph sup = web.withSuperNode(0, 16_000);
        System.out.println();
        System.out.println(f("O mesmo grafo com um supernó: o vértice 0 ganha links para 16.000 vértices (grau de saída %s)", n0(sup.outDeg(0))));
        partitionTable("Com supernó", sup);
        System.out.println("  (no vertex-cut, 'remotas' = mensagens de sincronização entre réplicas ÷ arestas)");
    }

    static void partitionTable(String label, Graph g) {
        System.out.println(f("  %-36s %9s %14s %14s %11s %11s", label + ": estratégia", "remotas", "lento/média", "superpasso", "replicação", "maior fatia"));
        String[] names = {"hash do id (edge-cut)", "intervalo de ids (edge-cut)", "intervalo equilibrado por arestas"};
        int[][] parts = {Pregel.hashPartition(g.n, W), Pregel.rangePartition(g.n, W), Pregel.edgeBalancedRange(g, W)};
        for (int i = 0; i < 3; i++) {
            Pregel p = new Pregel(g, parts[i], W, new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 0, 3)).run(10);
            Pregel.Step s = p.steps.get(1);
            double imb = (s.msComb() - Pregel.BARRIER_MS) / (s.avgMsComb() - Pregel.BARRIER_MS);
            long[] edges = new long[W];
            for (int v = 0; v < g.n; v++) edges[parts[i][v]] += g.outDeg(v);
            long maxE = Arrays.stream(edges).max().orElse(0);
            System.out.println(f("  %-36s %9s %13.2f× %11.2f ms %11s %11s", names[i],
                pct((double) s.combRemote() / g.m()), imb, s.msComb(), "1,00", pct((double) maxE / g.m())));
        }
        for (boolean greedy : new boolean[]{false, true}) {
            Models.VertexCut vc = Models.vertexCut(g, W, greedy);
            System.out.println(f("  %-36s %9s %13.2f× %11.2f ms %11s %11s",
                greedy ? "vertex-cut guloso (PowerGraph)" : "vertex-cut aleatório (hash da aresta)",
                pct((double) vc.syncMsgs() / g.m()), vc.imbalance(), vc.ms(), f("%.2f", vc.replication()), pct(vc.maxEdgeShare())));
        }
    }

    // ------------------------------------------------------------------ 6
    static double[] scenario6(Graph g) {
        title("6. MapReduce iterativo × Spark × Pregel: 30 iterações de PageRank em escala");
        Pregel p = new Pregel(g, Pregel.hashPartition(g.n, W), W, new Algorithms.PageRank(Algorithms.Dangling.REDISTRIBUTE, 0, 3)).run(10);
        Pregel.Step s = p.steps.get(1);
        double avgDeg = (double) g.m() / g.n;
        double rawRemote = (double) s.rawRemote() / g.m();
        double combRemote = (double) s.combRemote() / g.m();
        double comb = (double) s.comb() / g.m();
        System.out.println(f("Premissas: %s milhões de vértices, grau médio %.2f (medido), %d máquinas; disco %d MB/s e rede %d MB/s por máquina;",
            f("%.0f", Models.SCALE_N / 1e6), avgDeg, Models.SCALE_W, (int) (Models.DISK / 1e6), (int) (Models.NET / 1e6)));
        System.out.println(f("  vértice %d B, aresta %d B, mensagem %d B; remotas por aresta: %s sem combiner, %s com (medido, cenário 3);",
            (int) Models.VERTEX_B, (int) Models.EDGE_B, (int) Models.MSG_B, pct(rawRemote), pct(combRemote)));
        System.out.println("  MapReduce: 15 s de agendamento por job, saída no DFS com 3 réplicas; Spark: 0,3 s por estágio. CPU fora da conta.");
        System.out.println(f("  %-28s %12s %14s %14s", "motor", "carga", "por iteração", "30 iterações"));
        Models.Iter[] it = Models.engines(avgDeg, rawRemote, combRemote, 30);
        for (Models.Iter x : it)
            System.out.println(f("  %-28s %10.1f s %12.1f s %12.1f s (%s)", x.name(), x.loadS(), x.perIterS(), x.totalS(), mins(x.totalS())));
        System.out.println(f("  MapReduce ÷ Pregel: %.1f×; Spark ÷ Pregel: %.1f×", it[0].totalS() / it[2].totalS(), it[1].totalS() / it[2].totalS()));
        return new double[]{avgDeg, comb, combRemote, it[2].perIterS()};
    }

    static String mins(double s) {
        return s >= 60 ? f("%.1f min", s / 60) : f("%.0f s", s);
    }

    // ------------------------------------------------------------------ 7
    static void scenario7(Graph g, double[] fr) {
        title("7. Tolerância a falha: checkpoint a cada k superpassos, um worker cai no superpasso 23");
        double avgDeg = fr[0], comb = fr[1], step = fr[3];
        double ck = Models.checkpointCost(avgDeg, comb);
        System.out.println(f("Mesma escala do cenário 6: superpasso de %.2f s; checkpoint (valores + mensagens recebidas, 3 réplicas) custa %.2f s;", step, ck));
        System.out.println("  detecção da falha 30 s; o substituto recarrega a partição do grafo; todos voltam ao último checkpoint.");
        System.out.println(f("  %-12s %12s %16s %16s %14s", "checkpoint", "checkpoints", "sem falha", "com a falha", "refeitos"));
        int[] ks = {0, 1, 2, 5, 10, 15};
        for (Models.Ckpt c : Models.checkpoints(avgDeg, comb, step, 30, 23, ks))
            System.out.println(f("  %-12s %12d %14.1f s %14.1f s %11d sup.", c.interval(), c.checkpoints(), c.noFailS(), c.failS(), c.redone()));
        double mtbf = 4 * 3600;
        double young = Math.sqrt(2 * ck * mtbf);
        System.out.println(f("  intervalo de Young √(2 × custo × MTBF), com MTBF de 4 h para o cluster: %.0f s ≈ %.0f superpassos", young, young / step));
    }

    // ------------------------------------------------------------------ 8
    static void scenario8(Graph g) {
        title("8. Síncrono (Jacobi) × Gauss-Seidel × delta: quanto trabalho até o mesmo erro");
        double[] ref = Algorithms.referencePageRank(g, Algorithms.Dangling.IGNORE);
        Graph in = g.transpose();
        double tol = 1e-6;
        System.out.println("Formulação sem redistribuir (mesmo ponto fixo nos três, ranking igual ao do cenário 2). Meta: erro L1 < 1e-6.");
        int jac = Models.jacobi(g, ref, tol);
        int gs = Models.gaussSeidel(g, in, ref, tol, false);
        int gsr = Models.gaussSeidel(g, in, ref, tol, true);
        System.out.println(f("  Jacobi (BSP, cada superpasso usa só valores do anterior): %d iterações, %s mensagens", jac, n0((long) jac * g.m())));
        System.out.println(f("  Gauss-Seidel em ordem de id: %d varreduras, %s leituras de aresta", gs, n0((long) gs * g.m())));
        System.out.println(f("  Gauss-Seidel em ordem inversa: %d varreduras, %s leituras de aresta", gsr, n0((long) gsr * g.m())));
        for (double eps : new double[]{1e-9, 1e-10, 1e-11}) {
            Models.DeltaPageRank dp = new Models.DeltaPageRank(g.n, eps);
            Pregel p = new Pregel(g, Pregel.hashPartition(g.n, W), W, dp).run(10_000);
            double err = Algorithms.l1(p.value, ref);
            int jSame = Models.jacobi(g, ref, err);
            long computed = p.steps.stream().mapToLong(Pregel.Step::computed).sum();
            System.out.println(f("  delta (manda quando o resíduo > %.0e): %d superpassos, erro L1 %.2e, %s mensagens; Jacobi até o mesmo erro: %d iterações, %s mensagens; vértices computados %s do Jacobi",
                eps, p.steps.size(), err, n0(p.totalRaw()), jSame, n0((long) jSame * g.m()), pct((double) computed / ((long) jSame * g.n))));
        }
        Graph g2 = g.withRandomEdges(2026, 200);
        double[] ref2 = Algorithms.referencePageRank(g2, Algorithms.Dangling.IGNORE);
        System.out.println(f("Atualização incremental: entram %d arestas novas (%s) e o PageRank parte da solução anterior.",
            g2.m() - g.m(), pct((double) (g2.m() - g.m()) / g.m())));
        System.out.println(f("  erro da solução antiga no grafo novo: %.2e", Algorithms.l1(ref, ref2)));
        for (double eps : new double[]{1e-10, 1e-11}) {
            Models.DeltaPageRank dp = new Models.DeltaPageRank(eps, Models.residual(g2, ref), ref);
            Pregel p = new Pregel(g2, Pregel.hashPartition(g2.n, W), W, dp).run(10_000);
            double err = Algorithms.l1(p.value, ref2);
            int jWarm = Models.jacobiFrom(g2, ref, ref2, err);
            int jCold = Models.jacobi(g2, ref2, err);
            long computed = p.steps.stream().mapToLong(Pregel.Step::computed).sum();
            System.out.println(f("  delta a quente (resíduo > %.0e): %d superpassos, erro %.2e, %s mensagens, %s vértices computados",
                eps, p.steps.size(), err, n0(p.totalRaw()), n0(computed)));
            System.out.println(f("    Jacobi até o mesmo erro: a quente %d iterações (%s mensagens), do zero %d (%s); o delta manda %s do Jacobi a quente",
                jWarm, n0((long) jWarm * g2.m()), jCold, n0((long) jCold * g2.m()), pct((double) p.totalRaw() / ((long) jWarm * g2.m()))));
        }
    }

    static String actives(Pregel p) {
        StringBuilder sb = new StringBuilder();
        for (Pregel.Step s : p.steps) sb.append(sb.length() == 0 ? "" : " ").append(s.computed());
        return sb.toString();
    }

    static int countDistinct(double[] a) {
        java.util.TreeSet<Double> s = new java.util.TreeSet<>();
        for (double x : a) s.add(x);
        return s.size();
    }
}
