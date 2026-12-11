package systemdesign.ratelimiting.distributed;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Núcleo da simulação: tráfego de um cliente, distribuição entre gateways, execução de um limitador
 * e as métricas por janela de 1 minuto. Tudo em milissegundos de tempo simulado, com semente fixa.
 */
final class Sim {

    private Sim() {
    }

    static final long WINDOW = 60_000;

    /** Como o balanceador espalha as requisições do cliente. */
    enum Lb { ROUND_ROBIN, RANDOM, STICKY, WEIGHTED }

    /** Chegadas de Poisson com a taxa dada (requisições por minuto) no intervalo [from, to). */
    static long[] poisson(Random r, double perMinute, long from, long to) {
        double perMs = perMinute / WINDOW;
        List<Long> out = new ArrayList<>();
        double t = from;
        while (true) {
            t += -Math.log(1 - r.nextDouble()) / perMs;
            if (t >= to) break;
            out.add((long) t);
        }
        long[] a = new long[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    /** n requisições espaçadas por igual em [from, to). */
    static long[] even(int n, long from, long to) {
        long[] a = new long[n];
        for (int i = 0; i < n; i++) a[i] = from + (long) ((double) i * (to - from) / n);
        return a;
    }

    static long[] concat(long[]... parts) {
        int n = 0;
        for (long[] p : parts) n += p.length;
        long[] a = new long[n];
        int i = 0;
        for (long[] p : parts) {
            System.arraycopy(p, 0, a, i, p.length);
            i += p.length;
        }
        Arrays.sort(a);
        return a;
    }

    /**
     * Escolhe o gateway de cada requisição. STICKY: o cliente mantém {@code sticky} conexões abertas
     * (keep-alive), e cada uma fica presa a um gateway. WEIGHTED: usa {@code weights}.
     */
    static int[] assign(Random r, int count, int n, Lb lb, int sticky, double[] weights) {
        int[] g = new int[count];
        for (int i = 0; i < count; i++) {
            g[i] = switch (lb) {
                case ROUND_ROBIN -> i % n;
                case RANDOM -> r.nextInt(n);
                case STICKY -> r.nextInt(sticky);
                case WEIGHTED -> {
                    double x = r.nextDouble();
                    int k = 0;
                    while (k < weights.length - 1 && x >= weights[k]) {
                        x -= weights[k];
                        k++;
                    }
                    yield k;
                }
            };
        }
        return g;
    }

    /** Um limitador visto pelos gateways: decide cada requisição e conta as idas ao contador central. */
    abstract static class Limiter {
        long calls;       // todas as chamadas ao central (no caminho ou em segundo plano)
        int blocking;     // chamadas que a última requisição esperou
        abstract String name();
        abstract boolean admit(long t, int gw);
    }

    /** Latência de ida e volta ao central, em ms, sorteada por gateway (lognormal). */
    interface Rtt {
        double sample(Random r, int gw);

        static Rtt lognormal(double medianMs, double sigma) {
            return (r, gw) -> medianMs * Math.exp(sigma * r.nextGaussian());
        }
    }

    record Result(String name, long sent, long allowed, long over, long wrong, double callsPerReq,
                  double blockingPct, double p50, double p99, long[] allowedPerMin, long[] sentPerMin) {
    }

    /**
     * Roda o limitador sobre as requisições. Por minuto m, com limite L: acima do limite =
     * max(0, aceitas − L); rejeitadas indevidamente = max(0, min(enviadas, L) − aceitas).
     */
    static Result run(Limiter lim, long[] t, int[] gw, int limit, Rtt rtt, long seed) {
        Random r = new Random(seed);
        int minutes = (int) (t.length == 0 ? 1 : t[t.length - 1] / WINDOW + 1);
        long[] sent = new long[minutes];
        long[] ok = new long[minutes];
        double[] lat = new double[t.length];
        long blocked = 0;
        for (int i = 0; i < t.length; i++) {
            lim.blocking = 0;
            boolean a = lim.admit(t[i], gw[i]);
            int m = (int) (t[i] / WINDOW);
            sent[m]++;
            if (a) ok[m]++;
            double l = 0;
            for (int k = 0; k < lim.blocking; k++) l += rtt.sample(r, gw[i]);
            if (lim.blocking > 0) blocked++;
            lat[i] = l;
        }
        long allowed = 0, over = 0, wrong = 0;
        for (int m = 0; m < minutes; m++) {
            allowed += ok[m];
            over += Math.max(0, ok[m] - limit);
            wrong += Math.max(0, Math.min(sent[m], limit) - ok[m]);
        }
        Arrays.sort(lat);
        double p50 = lat.length == 0 ? 0 : lat[lat.length / 2];
        double p99 = lat.length == 0 ? 0 : lat[(int) (lat.length * 0.99)];
        return new Result(lim.name(), t.length, allowed, over, wrong, (double) lim.calls / Math.max(1, t.length),
                100.0 * blocked / Math.max(1, t.length), p50, p99, ok, sent);
    }
}
