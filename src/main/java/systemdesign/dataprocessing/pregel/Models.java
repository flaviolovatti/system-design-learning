package systemdesign.dataprocessing.pregel;

import java.util.Arrays;

/** Vertex-cut, modelos de custo em escala declarada e as variantes de PageRank fora do BSP puro. */
final class Models {
    private Models() {
    }

    /** Resultado de um vertex-cut: fator de replicação e tempo modelado de um superpasso de PageRank. */
    record VertexCut(double replication, double imbalance, long syncMsgs, double ms, double maxEdgeShare) {
    }

    /**
     * Vertex-cut no estilo PowerGraph: as arestas são distribuídas e o vértice vira réplicas
     * (uma mestra e espelhos). Por superpasso: cada worker soma as contribuições das suas arestas;
     * cada espelho manda a soma parcial para a mestra (gather) e recebe o valor novo (scatter).
     * Dois barreiras por superpasso (gather e scatter). Greedy = regra "oblivious" do PowerGraph.
     */
    static VertexCut vertexCut(Graph g, int w, boolean greedy) {
        int n = g.n;
        int[] replicas = new int[n]; // bitmask de workers que têm o vértice
        long[] edges = new long[w];
        for (int u = 0; u < n; u++)
            for (int i = g.off[u]; i < g.off[u + 1]; i++) {
                int v = g.adj[i];
                int target;
                if (!greedy) {
                    target = Integer.remainderUnsigned(Rng.mix(u * 0x9E3779B1 + v), w);
                } else {
                    int both = replicas[u] & replicas[v];
                    int any = replicas[u] | replicas[v];
                    int cand = both != 0 ? both : any != 0 ? any : (1 << w) - 1;
                    target = -1;
                    for (int k = 0; k < w; k++)
                        if ((cand & (1 << k)) != 0 && (target < 0 || edges[k] < edges[target])) target = k;
                    // regra de equilíbrio: se o candidato já está muito acima da média, usa o menos carregado
                    long total = 0;
                    for (long x : edges) total += x;
                    if (edges[target] > 1.10 * (total / (double) w) + 50) {
                        for (int k = 0; k < w; k++) if (edges[k] < edges[target]) target = k;
                    }
                }
                edges[target]++;
                replicas[u] |= 1 << target;
                replicas[v] |= 1 << target;
            }
        double[] us = new double[w];
        long sync = 0, totalRep = 0;
        for (int v = 0; v < n; v++) {
            if (replicas[v] == 0) replicas[v] = 1 << Integer.remainderUnsigned(Rng.mix(v), w);
            int cnt = Integer.bitCount(replicas[v]);
            totalRep += cnt;
            int pick = Integer.remainderUnsigned(Rng.mix(v), cnt);
            int master = -1;
            for (int k = 0, seen = 0; k < w; k++)
                if ((replicas[v] & (1 << k)) != 0 && seen++ == pick) master = k;
            us[master] += Pregel.US_VERTEX;
            for (int k = 0; k < w; k++) {
                if (k == master || (replicas[v] & (1 << k)) == 0) continue;
                sync += 2;
                us[k] += Pregel.US_MSG + Pregel.US_REMOTE + Pregel.US_MSG; // manda a parcial, recebe o valor
                us[master] += Pregel.US_MSG + Pregel.US_REMOTE + Pregel.US_MSG; // recebe a parcial, manda o valor
            }
        }
        long maxE = 0, sumE = 0;
        for (int k = 0; k < w; k++) {
            us[k] += edges[k] * 2 * Pregel.US_MSG;
            maxE = Math.max(maxE, edges[k]);
            sumE += edges[k];
        }
        double max = Arrays.stream(us).max().orElse(0);
        double avg = Arrays.stream(us).average().orElse(0);
        return new VertexCut((double) totalRep / n, max / avg, sync, max / 1000 + 2 * Pregel.BARRIER_MS, (double) maxE / sumE);
    }

    // ---------------------------------------------------------------- escala declarada

    /** Premissas do modelo em escala (cenários 6 e 7). */
    static final double SCALE_N = 50e6, DISK = 200e6, NET = 125e6, VERTEX_B = 16, EDGE_B = 8, MSG_B = 12;
    static final int SCALE_W = 8;

    record Iter(String name, double loadS, double perIterS, double totalS) {
    }

    /**
     * Tempo de PageRank com 30 iterações em três motores, contando só disco, rede e overhead fixo
     * (a CPU por aresta é a mesma nos três e fica fora). avgDeg e as frações de mensagens remotas
     * vêm do grafo sintético medido.
     */
    static Iter[] engines(double avgDeg, double rawRemotePerEdge, double combRemotePerEdge, int iters) {
        double n = SCALE_N, m = n * avgDeg, w = SCALE_W;
        double graphB = n * VERTEX_B + m * EDGE_B;
        double load = graphB / w / DISK;
        // MapReduce: lê grafo + postos do DFS, map emite contribuições + estrutura do grafo,
        // spill local (grava e lê), shuffle pela rede, reduce grava no DFS com 3 réplicas.
        double mapOut = (m * MSG_B + graphB) / w;
        double mr = graphB / w / DISK + 2 * mapOut / DISK + mapOut * (w - 1) / w / NET
            + graphB / w / DISK + 2 * graphB / w / NET + 15.0;
        // Spark: grafo em cache na memória; só as contribuições combinadas no map vão para o shuffle
        // (gravadas e lidas no disco local e mandadas pela rede); 0,3 s de overhead de estágio.
        double sparkShuffle = m * combRemotePerEdge * MSG_B / w;
        double spark = 2 * sparkShuffle / DISK + sparkShuffle / NET + 0.3;
        // Pregel: grafo na memória; por superpasso só as mensagens remotas combinadas, mais a barreira.
        double pregel = m * combRemotePerEdge * MSG_B / w / NET + Pregel.BARRIER_MS / 1000;
        return new Iter[]{
            new Iter("MapReduce (Hadoop)", 0, mr, mr * iters),
            new Iter("Spark, grafo em cache", load, spark, load + spark * iters),
            new Iter("Pregel, grafo em memória", load, pregel, load + pregel * iters)
        };
    }

    record Ckpt(String interval, double noFailS, double failS, int redone, int checkpoints) {
    }

    /**
     * Checkpoint a cada k superpassos (0 = nunca), 30 superpassos, um worker cai no superpasso 23.
     * Checkpoint = valores dos vértices + mensagens recebidas, gravados no DFS com 3 réplicas.
     * Recuperação: detecção, o substituto recarrega a partição do grafo, todos voltam ao último
     * checkpoint e refazem os superpassos perdidos. Os tempos incluem a carga inicial do grafo.
     */
    static Ckpt[] checkpoints(double avgDeg, double combPerEdge, double superstepS, int total, int failAt, int[] intervals) {
        double n = SCALE_N, m = n * avgDeg, w = SCALE_W;
        double graphB = n * VERTEX_B + m * EDGE_B;
        double stateB = (n * 8 + m * combPerEdge * MSG_B) / w;
        double ckptS = stateB / DISK + 2 * stateB / NET;
        double detect = 30;
        double reload = graphB / w / DISK;
        Ckpt[] out = new Ckpt[intervals.length];
        for (int i = 0; i < intervals.length; i++) {
            int k = intervals[i];
            int nCk = k == 0 ? 0 : (total - 1) / k;
            double base = reload + total * superstepS + nCk * ckptS;
            int last = k == 0 ? 0 : (failAt / k) * k;
            if (last == failAt) last -= k;
            int redone = failAt - last;
            int ckBefore = k == 0 ? 0 : last / k;
            double restore = k == 0 || last == 0 ? reload : reload + stateB / DISK;
            double fail = reload + failAt * superstepS + (k == 0 ? 0 : (failAt - 1) / k) * ckptS
                + detect + restore + redone * superstepS
                + (total - failAt) * superstepS + (k == 0 ? 0 : nCk - (failAt - 1) / k) * ckptS;
            out[i] = new Ckpt(k == 0 ? "nunca" : "a cada " + k, base, fail, redone, nCk);
        }
        return out;
    }

    static double checkpointCost(double avgDeg, double combPerEdge) {
        double n = SCALE_N, m = n * avgDeg, w = SCALE_W;
        double stateB = (n * 8 + m * combPerEdge * MSG_B) / w;
        return stateB / DISK + 2 * stateB / NET;
    }

    // ---------------------------------------------------------------- síncrono × Gauss-Seidel × delta

    /** Jacobi (o BSP): iterações até o erro L1 contra a referência ficar abaixo de tol. */
    static int jacobi(Graph g, double[] ref, double tol) {
        int n = g.n;
        double d = 0.85;
        double[] r = new double[n], nx = new double[n];
        Arrays.fill(r, 1.0 / n);
        for (int it = 1; it <= 1000; it++) {
            Arrays.fill(nx, 0);
            for (int u = 0; u < n; u++) {
                int out = g.outDeg(u);
                if (out == 0) continue;
                double s = r[u] / out;
                for (int i = g.off[u]; i < g.off[u + 1]; i++) nx[g.adj[i]] += s;
            }
            for (int v = 0; v < n; v++) r[v] = (1 - d) / n + d * nx[v];
            if (Algorithms.l1(r, ref) < tol) return it;
        }
        return -1;
    }

    /** Gauss-Seidel: varre os vértices em ordem e já usa os valores novos dos que vieram antes. */
    static int gaussSeidel(Graph g, Graph in, double[] ref, double tol, boolean reverse) {
        int n = g.n;
        double d = 0.85;
        double[] r = new double[n];
        Arrays.fill(r, 1.0 / n);
        for (int it = 1; it <= 1000; it++) {
            for (int k = 0; k < n; k++) {
                int v = reverse ? n - 1 - k : k;
                double s = 0;
                for (int i = in.off[v]; i < in.off[v + 1]; i++) {
                    int u = in.adj[i];
                    s += r[u] / g.outDeg(u);
                }
                r[v] = (1 - d) / n + d * s;
            }
            if (Algorithms.l1(r, ref) < tol) return it;
        }
        return -1;
    }

    /**
     * PageRank por delta (residual push) no motor Pregel: o vértice guarda o resíduo que ainda não
     * repassou; só manda mensagem quando o resíduo passa de eps, e vota para parar. Sem eps,
     * todos mandariam sempre; com eps, a maior parte do grafo para cedo.
     */
    static final class DeltaPageRank implements Pregel.Program {
        final double eps;
        final double[] res;
        final double[] start;

        DeltaPageRank(int n, double eps) {
            this(eps, new double[n], null);
            java.util.Arrays.fill(res, 0.15 / n);
        }

        /** Partida a quente: valores de uma solução anterior e o resíduo que falta corrigir (pode ser negativo). */
        DeltaPageRank(double eps, double[] res, double[] start) {
            this.eps = eps;
            this.res = res;
            this.start = start;
        }

        public Pregel.Combine combine() {
            return Pregel.Combine.SUM;
        }

        public double init(Pregel p, int v) {
            return start == null ? 0 : start[v];
        }

        public void compute(Pregel p, int v, boolean has, double msg) {
            if (has) res[v] += msg;
            if (Math.abs(res[v]) > eps) {
                double x = res[v];
                res[v] = 0;
                p.value[v] += x;
                int out = p.g.outDeg(v);
                if (out > 0) {
                    double share = 0.85 * x / out;
                    for (int i = p.g.off[v]; i < p.g.off[v + 1]; i++) p.send(p.g.adj[i], share);
                }
            }
            p.voteToHalt(v);
        }
    }

    /** Resíduo para partir de r no grafo g: (b + d·Σ r[u]/out(u)) − r[v]. */
    static double[] residual(Graph g, double[] r) {
        int n = g.n;
        double[] nx = new double[n];
        for (int u = 0; u < n; u++) {
            int out = g.outDeg(u);
            if (out == 0) continue;
            for (int i = g.off[u]; i < g.off[u + 1]; i++) nx[g.adj[i]] += r[u] / out;
        }
        double[] res = new double[n];
        for (int v = 0; v < n; v++) res[v] = 0.15 / n + 0.85 * nx[v] - r[v];
        return res;
    }

    /** Jacobi partindo de r0: iterações até o erro L1 contra ref < tol. */
    static int jacobiFrom(Graph g, double[] r0, double[] ref, double tol) {
        int n = g.n;
        double[] r = r0.clone(), nx = new double[n];
        if (Algorithms.l1(r, ref) < tol) return 0;
        for (int it = 1; it <= 1000; it++) {
            Arrays.fill(nx, 0);
            for (int u = 0; u < n; u++) {
                int out = g.outDeg(u);
                if (out == 0) continue;
                double s = r[u] / out;
                for (int i = g.off[u]; i < g.off[u + 1]; i++) nx[g.adj[i]] += s;
            }
            for (int v = 0; v < n; v++) r[v] = 0.15 / n + 0.85 * nx[v];
            if (Algorithms.l1(r, ref) < tol) return it;
        }
        return -1;
    }
}
