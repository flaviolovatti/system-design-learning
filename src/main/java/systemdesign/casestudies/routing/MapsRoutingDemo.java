package systemdesign.casestudies.routing;

import static systemdesign.common.Console.title;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/**
 * Estudo de caso: serviço de mapas e rotas em 7 cenários sobre a mesma malha sintética
 * (100 × 100 cruzamentos, ~10 km × 10 km, semente fixa). Acompanhe com
 * docs/casestudies/96-maps-routing.html. O trabalho é medido em nós assentados e arestas
 * relaxadas, não em milissegundos de CPU: assim a saída é a mesma em toda execução.
 */
public class MapsRoutingDemo {

    static final long SEED = 96;
    static RoadNetwork g;
    static int[][] pairs;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        g = new RoadNetwork(100, 100, SEED, 0.12);
        pairs = g.pairs(300, SEED + 1);
        ContractionHierarchy ch = scenario1_algorithms();
        scenario2_inadmissible();
        scenario3_ordering(ch);
        scenario4_liveTraffic(ch);
        scenario5_regions();
        scenario6_eta();
        scenario7_matrix(ch);
    }

    static String f(long v) { return String.format("%,d", v); }
    static String f1(double v) { return String.format("%,.1f", v); }
    static String f2(double v) { return String.format("%,.2f", v); }

    static ContractionHierarchy scenario1_algorithms() {
        title("Cenário 1 — Quantos cruzamentos cada algoritmo examina");
        int[] cnt = new int[3];
        for (int c : g.cls) cnt[c]++;
        System.out.printf("Malha: %s cruzamentos, %s ruas (%s locais, %s de avenida, %s de expressa)%n",
                f(g.n), f(g.m), f(cnt[0]), f(cnt[1]), f(cnt[2]));
        System.out.println("Velocidades: local 30 km/h, avenida 50 km/h, expressa 100 km/h; 12% das ruas locais removidas.");
        System.out.printf("Consultas: %d pares origem-destino sorteados.%n%n", pairs.length);

        long[][] lm = landmarks(8);
        ContractionHierarchy ch = new ContractionHierarchy(g, g.free, false, SEED);
        ch.initQueryBuffers();
        String[] names = {"Dijkstra", "Dijkstra bidirecional", "A* (linha reta a 100 km/h)", "ALT (A* + 8 landmarks)", "Contraction hierarchies"};
        long[] settled = new long[5], relaxed = new long[5];
        int[] maxS = new int[5], ok = new int[5];
        for (int[] p : pairs) {
            long ref = Search.dijkstra(g, g.free, p[0], p[1]).dist();
            Search.Result[] r = {
                    Search.dijkstra(g, g.free, p[0], p[1]),
                    Search.bidirectional(g, g.free, p[0], p[1]),
                    Search.astar(g, g.free, p[0], p[1], Search.straightLine(g, 100)),
                    Search.astar(g, g.free, p[0], p[1], Search.landmarks(lm)),
                    ch.query(p[0], p[1])};
            for (int k = 0; k < 5; k++) {
                settled[k] += r[k].settled(); relaxed[k] += r[k].relaxed();
                maxS[k] = Math.max(maxS[k], r[k].settled());
                if (r[k].dist() == ref) ok[k]++;
            }
        }
        System.out.printf("%-30s %12s %12s %10s %8s %10s%n", "algoritmo", "assentados", "relaxadas", "máx", "certas", "× Dijkstra");
        for (int k = 0; k < 5; k++)
            System.out.printf("%-30s %12s %12s %10s %5d/%d %10s%n", names[k], f1(settled[k] / (double) pairs.length),
                    f1(relaxed[k] / (double) pairs.length), f(maxS[k]), ok[k], pairs.length,
                    f1(settled[0] / (double) settled[k]) + "×");
        System.out.printf("%nPré-processamento: ALT guarda 8 × %s distâncias (%s valores); CH adiciona %s atalhos às %s ruas (%s arestas na busca).%n",
                f(g.n), f(8L * g.n), f(ch.shortcuts), f(g.m), f(ch.edges()));
        return ch;
    }

    /** Landmarks espalhados na borda: cantos e meios dos lados. */
    static long[][] landmarks(int k) {
        int W = g.w - 1, H = g.h - 1;
        int[] ids = {g.node(0, 0), g.node(W, H), g.node(W, 0), g.node(0, H), g.node(W / 2, 0), g.node(W / 2, H), g.node(0, H / 2), g.node(W, H / 2)};
        long[][] d = new long[k][];
        for (int i = 0; i < k; i++) d[i] = Search.allDistances(g, g.free, ids[i]);
        return d;
    }

    static void scenario2_inadmissible() {
        title("Cenário 2 — Heurística que superestima: mais rápido, mas rota errada");
        System.out.println("A* estima o tempo restante como distância em linha reta / velocidade suposta.");
        System.out.println("Só é admissível se a velocidade suposta for ≥ a maior da malha (100 km/h).\n");
        System.out.printf("%-26s %12s %10s %14s %14s%n", "velocidade suposta", "assentados", "erradas", "atraso médio*", "pior atraso");
        double[] speeds = {100, 70, 50, 30, 15};
        for (double sp : speeds) {
            long settled = 0; int wrong = 0; double extraSum = 0, worst = 0;
            for (int[] p : pairs) {
                long ref = Search.dijkstra(g, g.free, p[0], p[1]).dist();
                Search.Result r = Search.astar(g, g.free, p[0], p[1], Search.straightLine(g, sp));
                settled += r.settled();
                if (r.dist() != ref) {
                    wrong++;
                    double ex = (r.dist() - ref) * 100.0 / ref;
                    extraSum += ex; worst = Math.max(worst, ex);
                }
            }
            System.out.printf("%-26s %12s %7d/%d %13s%% %13s%%%n", f(Math.round(sp)) + " km/h" + (sp >= 100 ? " (admissível)" : ""),
                    f1(settled / (double) pairs.length), wrong, pairs.length, wrong == 0 ? "0,0" : f1(extraSum / wrong), f1(worst));
        }
        System.out.println("* média só entre as rotas erradas, em % do tempo ótimo.");
    }

    static void scenario3_ordering(ContractionHierarchy chGood) {
        title("Cenário 3 — Pré-processamento da CH: a ordem de contração decide tudo");
        RoadNetwork small = g;
        ContractionHierarchy chRand = new ContractionHierarchy(small, small.free, true, SEED);
        chRand.initQueryBuffers();
        System.out.printf("%-34s %10s %12s %14s %12s %8s%n", "ordem", "atalhos", "arestas", "testemunhas", "assentados", "certas");
        ContractionHierarchy[] all = {chGood, chRand};
        String[] names = {"heurística (diferença de arestas)", "aleatória"};
        for (int k = 0; k < 2; k++) {
            ContractionHierarchy c = all[k];
            long settled = 0; int ok = 0;
            for (int[] p : pairs) {
                Search.Result r = c.query(p[0], p[1]);
                settled += r.settled();
                if (r.dist() == Search.dijkstra(g, g.free, p[0], p[1]).dist()) ok++;
            }
            System.out.printf("%-34s %10s %12s %14s %12s %5d/%d%n", names[k], f(c.shortcuts), f(c.edges()), f(c.witnessSearches),
                    f1(settled / (double) pairs.length), ok, pairs.length);
        }
        int[] byClass = new int[3], all3 = new int[3]; int top = g.n / 100;
        for (int v = 0; v < g.n; v++) {
            int best = 0;
            for (int i = g.adjStart[v]; i < g.adjStart[v + 1]; i++) best = Math.max(best, g.cls[g.adjEdge[i]]);
            all3[best]++;
            if (chGood.rank[v] >= g.n - top) byClass[best]++;
        }
        System.out.printf("%nNa ordem aleatória não há prioridade a recalcular: as testemunhas são só as da contração.%n");
        System.out.printf("Os %d nós mais importantes da ordem heurística (1%% do topo): %d%% em expressa, %d%% em avenida, %d%% só em ruas locais.%n",
                top, byClass[2] * 100 / top, byClass[1] * 100 / top, byClass[0] * 100 / top);
        System.out.printf("Na malha inteira: %s%% em expressa, %s%% em avenida, %s%% só em locais: a expressa aparece %s× mais no topo.%n",
                f1(all3[2] * 100.0 / g.n), f1(all3[1] * 100.0 / g.n), f1(all3[0] * 100.0 / g.n),
                f1((byClass[2] / (double) top) / (all3[2] / (double) g.n)));
    }

    /** Engarrafamento: expressa x = 30 de y = 20 a 60 fica 6× mais lenta; avenidas do centro 2×. */
    static int[] jam() {
        int[] w = g.free.clone();
        for (int e = 0; e < g.m; e++) {
            int a = g.eu[e], b = g.ev[e];
            int ax = g.col(a), ay = g.row(a), bx = g.col(b), by = g.row(b);
            if (g.cls[e] == RoadNetwork.HIGHWAY && ax == 30 && bx == 30 && Math.min(ay, by) >= 20 && Math.max(ay, by) <= 60) w[e] *= 6;
            else if (g.cls[e] == RoadNetwork.AVENUE && Math.min(ax, bx) >= 40 && Math.max(ax, bx) <= 60 && Math.min(ay, by) >= 40 && Math.max(ay, by) <= 60) w[e] *= 2;
        }
        return w;
    }

    static void scenario4_liveTraffic(ContractionHierarchy chFree) {
        title("Cenário 4 — Trânsito ao vivo: a CH pré-calculada fica velha");
        int[] now = jam();
        int changed = 0;
        for (int e = 0; e < g.m; e++) if (now[e] != g.free[e]) changed++;
        System.out.printf("Mudança: %d ruas mais lentas (expressa x=30 entre y=20 e 60 a 1/6 da velocidade; avenidas do centro à metade).%n%n", changed);
        int affected = 0; double extraSum = 0, worst = 0, etaErrSum = 0, etaErrWorst = 0;
        for (int[] p : pairs) {
            Search.Result old = Search.dijkstra(g, g.free, p[0], p[1]);
            long stalePromise = old.dist();
            long staleReal = Search.cost(Search.path(g, old.parentEdge(), p[0], p[1]), now);
            long best = Search.dijkstra(g, now, p[0], p[1]).dist();
            if (staleReal != best) {
                affected++;
                double ex = (staleReal - best) * 100.0 / best;
                extraSum += ex; worst = Math.max(worst, ex);
            }
            double err = (staleReal - stalePromise) * 100.0 / staleReal;
            etaErrSum += err; etaErrWorst = Math.max(etaErrWorst, err);
        }
        System.out.printf("Rotas da CH velha que já não são as melhores: %d/%d (em média %s%% mais lentas, pior %s%%).%n",
                affected, pairs.length, f1(affected == 0 ? 0 : extraSum / affected), f1(worst));
        System.out.printf("ETA prometido × tempo real na rota velha: erro médio %s%%, pior %s%% para menos.%n%n", f1(etaErrSum / pairs.length), f1(etaErrWorst));

        ContractionHierarchy rebuilt = new ContractionHierarchy(g, now, false, SEED);
        CustomizableCH cch = new CustomizableCH(g);
        cch.customize(g.free);
        long triFree = cch.triangles;
        cch.customize(now);
        int ok = 0; long settled = 0;
        for (int[] p : pairs) {
            Search.Result r = cch.query(p[0], p[1]);
            settled += r.settled();
            if (r.dist() == Search.dijkstra(g, now, p[0], p[1]).dist()) ok++;
        }
        System.out.printf("%-40s %s%n", "Refazer a CH com os pesos novos:", f(rebuilt.witnessSearches) + " buscas de testemunha, " + f(rebuilt.witnessSettled) + " nós assentados nelas");
        System.out.printf("%-40s %s%n", "CCH, fase 1 (só topologia, uma vez):", f(cch.shortcuts()) + " atalhos (CH clássica: " + f(chFree.shortcuts) + ")");
        System.out.printf("%-40s %s%n", "CCH, fase 2 (customizar os pesos):", f(cch.triangles) + " triângulos, nenhuma busca (" + (triFree == cch.triangles ? "o mesmo número" : "outro número") + " para qualquer trânsito)");
        System.out.printf("%-40s %d/%d certas, %s assentados por consulta%n", "CCH com o trânsito atual:", ok, pairs.length, f1(settled / (double) pairs.length));
    }

    static void scenario5_regions() {
        title("Cenário 5 — Regiões: o mapa em pedaços, e só o pedaço que mudou é refeito");
        RegionOverlay ov = new RegionOverlay(g, 10, g.free);
        System.out.printf("Regiões de 10 × 10 cruzamentos: %d regiões, %s nós de fronteira (%s%%), %s ruas de corte, %s arestas nas cliques.%n",
                ov.regions, f(ov.boundaryNodes), f1(ov.boundaryNodes * 100.0 / g.n), f(ov.cutEdges), f(ov.cliqueEdges));
        System.out.printf("Montar todas as cliques: %s nós assentados.%n%n", f(ov.buildSettled));
        long sD = 0, sO = 0; int ok = 0;
        for (int[] p : pairs) {
            Search.Result d = Search.dijkstra(g, g.free, p[0], p[1]);
            Search.Result o = ov.query(p[0], p[1], g.free);
            sD += d.settled(); sO += o.settled();
            if (d.dist() == o.dist()) ok++;
        }
        System.out.printf("Consulta: Dijkstra %s assentados × overlay %s (%d/%d certas).%n",
                f1(sD / (double) pairs.length), f1(sO / (double) pairs.length), ok, pairs.length);
        int[] now = jam();
        int[] touched = new int[ov.regions];
        for (int e = 0; e < g.m; e++) if (now[e] != g.free[e]) { touched[ov.region[g.eu[e]]] = 1; touched[ov.region[g.ev[e]]] = 1; }
        int nTouched = 0; long cost = 0;
        for (int r = 0; r < ov.regions; r++) if (touched[r] == 1) { nTouched++; cost += ov.rebuild(r, now); }
        ok = 0;
        for (int[] p : pairs) if (ov.query(p[0], p[1], now).dist() == Search.dijkstra(g, now, p[0], p[1]).dist()) ok++;
        System.out.printf("Engarrafamento do cenário 4: %d de %d regiões afetadas; refazer só elas custa %s assentados (%s%% da montagem inteira); %d/%d certas depois.%n",
                nTouched, ov.regions, f(cost), f1(cost * 100.0 / (ov.buildSettled - cost)), ok, pairs.length);
    }

    static void scenario6_eta() {
        title("Cenário 6 — ETA: a rota é metade do problema, o trânsito é a outra");
        System.out.println("Saída às 8h. Tempo real = via livre × perfil das 8h por tipo de via × incidente × variação da rua.");
        System.out.println("Perfil das 8h (premissa): local 1,3×, avenida 1,8×, expressa 2,2×. Incidente: o engarrafamento do cenário 4.\n");
        double[] rush = {1.3, 1.8, 2.2};
        int[] jam = jam();
        int[] hist = new int[g.m], live = new int[g.m], real = new int[g.m];
        Random r = new Random(SEED + 6);
        for (int e = 0; e < g.m; e++) {
            double noise = 0.85 + 0.3 * r.nextDouble();
            double incident = jam[e] / (double) g.free[e];
            hist[e] = (int) Math.round(g.free[e] * rush[g.cls[e]]);
            live[e] = (int) Math.round(hist[e] * incident);
            real[e] = (int) Math.round(live[e] * noise);
        }
        int[][] models = {g.free, hist, live};
        String[] names = {"via livre", "histórico das 8h", "histórico + ao vivo"};
        System.out.printf("%-22s %16s %18s %16s %16s%n", "modelo", "erro médio ETA", "dentro de ±10%", "viagem real", "× melhor rota");
        double bestReal = 0;
        for (int[] p : pairs) bestReal += Search.dijkstra(g, real, p[0], p[1]).dist();
        for (int k = 0; k < 3; k++) {
            double errSum = 0, realSum = 0; int within = 0;
            for (int[] p : pairs) {
                Search.Result res = Search.dijkstra(g, models[k], p[0], p[1]);
                long eta = res.dist();
                long rt = Search.cost(Search.path(g, res.parentEdge(), p[0], p[1]), real);
                double err = Math.abs(eta - rt) * 100.0 / rt;
                errSum += err; realSum += rt;
                if (err <= 10) within++;
            }
            System.out.printf("%-22s %15s%% %15d/%d %13s min %15s%n", names[k], f1(errSum / pairs.length), within, pairs.length,
                    f1(realSum / pairs.length / 60000), f2(realSum / bestReal) + "×");
        }
        System.out.println("A variação de cada rua (±15%) ninguém prevê: ela é o piso do erro.");
    }

    static void scenario7_matrix(ContractionHierarchy ch) {
        title("Cenário 7 — Matriz muitos-para-muitos: 50 motoristas × 50 passageiros");
        Random r = new Random(SEED + 7);
        int k = 50;
        int[] src = new int[k], dst = new int[k];
        for (int i = 0; i < k; i++) { src[i] = r.nextInt(g.n); dst[i] = r.nextInt(g.n); }
        long[][] ref = new long[k][k];
        long oneToAll = 0;
        for (int i = 0; i < k; i++) {
            Search.Result res = Search.dijkstra(g, g.free, src[i], -1);
            long[] d = Search.allDistances(g, g.free, src[i]);
            oneToAll += res.settled();
            for (int j = 0; j < k; j++) ref[i][j] = d[dst[j]];
        }
        long p2p = 0, chP2p = 0;
        for (int i = 0; i < k; i++)
            for (int j = 0; j < k; j++) {
                p2p += Search.bidirectional(g, g.free, src[i], dst[j]).settled();
                chP2p += ch.query(src[i], dst[j]).settled();
            }
        // baldes: busca para cima de cada passageiro deixa (passageiro, distância) em cada nó que alcança;
        // busca para cima de cada motorista lê os baldes dos nós que alcança
        long[] tmp = new long[g.n]; Arrays.fill(tmp, Search.INF);
        int[] vis = new int[g.n];
        int[][] bucketT = new int[g.n][]; long[][] bucketD = new long[g.n][];
        int[] bsz = new int[g.n];
        long bucketSettled = 0, bucketEntries = 0, scanned = 0;
        for (int j = 0; j < k; j++) {
            int c = ch.upwardAll(dst[j], tmp, vis);
            bucketSettled += c;
            for (int q = 0; q < c; q++) {
                int v = vis[q];
                if (bucketT[v] == null) { bucketT[v] = new int[4]; bucketD[v] = new long[4]; }
                if (bsz[v] == bucketT[v].length) { bucketT[v] = Arrays.copyOf(bucketT[v], bsz[v] * 2); bucketD[v] = Arrays.copyOf(bucketD[v], bsz[v] * 2); }
                bucketT[v][bsz[v]] = j; bucketD[v][bsz[v]++] = tmp[v];
                bucketEntries++;
            }
            for (int q = 0; q < c; q++) tmp[vis[q]] = Search.INF;
        }
        long[][] m = new long[k][k];
        for (long[] row : m) Arrays.fill(row, Search.INF);
        for (int i = 0; i < k; i++) {
            int c = ch.upwardAll(src[i], tmp, vis);
            bucketSettled += c;
            for (int q = 0; q < c; q++) {
                int v = vis[q];
                for (int b = 0; b < bsz[v]; b++) {
                    scanned++;
                    m[i][bucketT[v][b]] = Math.min(m[i][bucketT[v][b]], tmp[v] + bucketD[v][b]);
                }
            }
            for (int q = 0; q < c; q++) tmp[vis[q]] = Search.INF;
        }
        int ok = 0;
        for (int i = 0; i < k; i++) for (int j = 0; j < k; j++) if (m[i][j] == ref[i][j]) ok++;
        System.out.printf("%-44s %16s%n", "estratégia", "nós assentados");
        System.out.printf("%-44s %16s%n", "2.500 Dijkstras bidirecionais", f(p2p));
        System.out.printf("%-44s %16s%n", "50 Dijkstras de um para todos", f(oneToAll));
        System.out.printf("%-44s %16s%n", "2.500 consultas CH", f(chP2p));
        System.out.printf("%-44s %16s  (+ %s leituras de balde)%n", "CH com baldes (100 buscas para cima)", f(bucketSettled), f(scanned));
        System.out.printf("%nBaldes guardados: %s entradas. Matriz com baldes igual à referência: %d/%d células.%n", f(bucketEntries), ok, k * k);
    }
}
