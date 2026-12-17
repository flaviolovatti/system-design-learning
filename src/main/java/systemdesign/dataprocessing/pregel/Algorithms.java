package systemdesign.dataprocessing.pregel;

import java.util.ArrayList;
import java.util.List;

/** Programas de vértice: PageRank, menor caminho de fonte única e componentes conexos. */
final class Algorithms {
    private Algorithms() {
    }

    /** Como tratar vértices sem link de saída (dangling). */
    enum Dangling { REDISTRIBUTE, IGNORE, SELF_LOOP }

    /**
     * PageRank no estilo do artigo do Pregel: o superpasso 0 só espalha 1/n; o superpasso s ≥ 1
     * soma o que chegou e calcula (1−d)/n + d·(soma + massa dangling/n). Agregador 0 = massa
     * dangling do superpasso, agregador 1 = soma de |novo − velho| (erro L1 entre iterações).
     */
    static final class PageRank implements Pregel.Program {
        final double d = 0.85;
        final Dangling mode;
        final double tol;
        final int maxIter;
        final List<Double> deltas = new ArrayList<>();
        Listener listener;

        interface Listener {
            void afterIteration(int iteration, double[] value);
        }

        PageRank(Dangling mode, double tol, int maxIter) {
            this.mode = mode;
            this.tol = tol;
            this.maxIter = maxIter;
        }

        public Pregel.Combine combine() {
            return Pregel.Combine.SUM;
        }

        public double init(Pregel p, int v) {
            return 1.0 / p.g.n;
        }

        public void compute(Pregel p, int v, boolean has, double msg) {
            int n = p.g.n;
            if (p.superstep >= 1) {
                double dang = mode == Dangling.REDISTRIBUTE ? p.agg[0] / n : 0;
                double nv = (1 - d) / n + d * (msg + dang);
                p.aggregate(1, Math.abs(nv - p.value[v]));
                p.value[v] = nv;
            }
            if (p.superstep < maxIter) {
                int out = p.g.outDeg(v);
                if (out == 0) {
                    if (mode == Dangling.SELF_LOOP) p.send(v, p.value[v]);
                    else p.aggregate(0, p.value[v]);
                } else {
                    double share = p.value[v] / out;
                    for (int i = p.g.off[v]; i < p.g.off[v + 1]; i++) p.send(p.g.adj[i], share);
                }
            } else {
                p.voteToHalt(v);
            }
        }

        public boolean master(Pregel p) {
            int it = p.superstep - 1;
            if (it < 1) return false;
            deltas.add(p.agg[1]);
            if (listener != null) listener.afterIteration(it, p.value);
            return p.agg[1] < tol || it >= maxIter;
        }

        int iterations() {
            return deltas.size();
        }
    }

    /** Menor caminho de fonte única com pesos: melhora a distância e repassa; combiner = mínimo. */
    static final class Sssp implements Pregel.Program {
        final int src;

        Sssp(int src) {
            this.src = src;
        }

        public Pregel.Combine combine() {
            return Pregel.Combine.MIN;
        }

        public double init(Pregel p, int v) {
            return v == src ? 0 : Double.POSITIVE_INFINITY;
        }

        public void compute(Pregel p, int v, boolean has, double msg) {
            boolean improved = p.superstep == 0 ? v == src : has && msg < p.value[v];
            if (improved) {
                if (p.superstep > 0) p.value[v] = msg;
                for (int i = p.g.off[v]; i < p.g.off[v + 1]; i++) p.send(p.g.adj[i], p.value[v] + p.g.wt[i]);
            }
            p.voteToHalt(v);
        }
    }

    /** Componentes conexos por propagação do menor rótulo (HashMin), sobre o grafo não dirigido. */
    static final class Components implements Pregel.Program {
        public Pregel.Combine combine() {
            return Pregel.Combine.MIN;
        }

        public double init(Pregel p, int v) {
            return v;
        }

        public void compute(Pregel p, int v, boolean has, double msg) {
            boolean changed = p.superstep == 0 || (has && msg < p.value[v]);
            if (changed) {
                if (p.superstep > 0) p.value[v] = msg;
                for (int i = p.g.off[v]; i < p.g.off[v + 1]; i++) p.send(p.g.adj[i], p.value[v]);
            }
            p.voteToHalt(v);
        }
    }

    /** Referência exata (laço simples, sem motor): itera até o erro L1 entre iterações < 1e-15. */
    static double[] referencePageRank(Graph g, Dangling mode) {
        int n = g.n;
        double d = 0.85;
        double[] r = new double[n];
        double[] nx = new double[n];
        java.util.Arrays.fill(r, 1.0 / n);
        for (int it = 0; it < 2000; it++) {
            java.util.Arrays.fill(nx, 0);
            double dang = 0;
            for (int u = 0; u < n; u++) {
                int out = g.outDeg(u);
                if (out == 0) {
                    if (mode == Dangling.SELF_LOOP) nx[u] += r[u];
                    else dang += r[u];
                } else {
                    double s = r[u] / out;
                    for (int i = g.off[u]; i < g.off[u + 1]; i++) nx[g.adj[i]] += s;
                }
            }
            double add = mode == Dangling.REDISTRIBUTE ? dang / n : 0;
            double delta = 0;
            for (int v = 0; v < n; v++) {
                double nv = (1 - d) / n + d * (nx[v] + add);
                delta += Math.abs(nv - r[v]);
                r[v] = nv;
            }
            if (delta < 1e-15) break;
        }
        return r;
    }

    static int[] topK(double[] r, int k) {
        Integer[] idx = new Integer[r.length];
        for (int i = 0; i < r.length; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> r[a] != r[b] ? Double.compare(r[b], r[a]) : Integer.compare(a, b));
        int[] t = new int[k];
        for (int i = 0; i < k; i++) t[i] = idx[i];
        return t;
    }

    static double l1(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += Math.abs(a[i] - b[i]);
        return s;
    }

    static double sum(double[] a) {
        double s = 0;
        for (double x : a) s += x;
        return s;
    }
}
