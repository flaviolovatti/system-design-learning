package systemdesign.observability.metrics;

import java.util.Arrays;

/**
 * Histograma no estilo Prometheus: contadores por faixa ("le" = menor ou igual ao limite), mais soma e total.
 *
 * Por que não guardar o p99 de cada servidor? Porque percentis não se somam nem se tiram média: o p99 de
 * 10 servidores juntos não é a média dos 10 p99. Já os contadores por faixa se somam: juntar os histogramas
 * de 10 servidores é somar faixa a faixa, e o percentil é estimado depois, do histograma somado.
 * O preço: o percentil sai aproximado, com erro limitado pela largura da faixa onde ele cai.
 */
public final class Histogram {

    /** Limites padrão de latência em ms (parecidos com os padrões dos clientes do Prometheus). */
    public static final double[] LATENCY_MS = {5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000};

    private final double[] bounds;
    private final long[] counts;    // counts[i] = observações em (bounds[i-1], bounds[i]]; o último é +Inf
    private double sum;
    private long total;

    public Histogram(double[] bounds) {
        this.bounds = bounds.clone();
        this.counts = new long[bounds.length + 1];
    }

    public void observe(double v) {
        int i = Arrays.binarySearch(bounds, v);
        if (i < 0) i = -i - 1;
        counts[i]++;
        sum += v;
        total++;
    }

    /** Juntar histogramas = somar faixa a faixa. */
    public Histogram merge(Histogram o) {
        Histogram h = new Histogram(bounds);
        for (int i = 0; i < counts.length; i++) h.counts[i] = counts[i] + o.counts[i];
        h.sum = sum + o.sum;
        h.total = total + o.total;
        return h;
    }

    /** Percentil estimado por interpolação linear dentro da faixa (como o histogram_quantile do Prometheus). */
    public double quantile(double q) {
        double rank = q * total;
        long acc = 0;
        for (int i = 0; i < counts.length; i++) {
            if (acc + counts[i] >= rank) {
                if (i == counts.length - 1) return bounds[bounds.length - 1];   // caiu em +Inf: só sabemos o limite
                double lo = i == 0 ? 0 : bounds[i - 1], hi = bounds[i];
                return lo + (hi - lo) * (rank - acc) / Math.max(1, counts[i]);
            }
            acc += counts[i];
        }
        return bounds[bounds.length - 1];
    }

    public double mean() {
        return total == 0 ? 0 : sum / total;
    }

    public long total() {
        return total;
    }

    public int series() {
        return counts.length + 2;     // uma série por faixa, mais _sum e _count
    }
}
