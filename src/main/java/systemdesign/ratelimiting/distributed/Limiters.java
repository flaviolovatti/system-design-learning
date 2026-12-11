package systemdesign.ratelimiting.distributed;

import java.util.HashMap;
import java.util.Map;

/** As estratégias para aplicar um limite global de L por minuto com N gateways. Janela fixa de 1 minuto. */
final class Limiters {

    private Limiters() {
    }

    static int win(long t) {
        return (int) (t / Sim.WINDOW);
    }

    /** Cada gateway aplica L/N sozinho, sem falar com ninguém. */
    static final class LocalSplit extends Sim.Limiter {
        final int[] perGw;
        final int[] count;
        final int[] w;
        final String label;

        LocalSplit(int limit, int n) {
            this(splitEven(limit, n), "local, L/N por gateway");
        }

        LocalSplit(int[] perGw, String label) {
            this.perGw = perGw;
            this.count = new int[perGw.length];
            this.w = new int[perGw.length];
            this.label = label;
        }

        static int[] splitEven(int limit, int n) {
            int[] a = new int[n];
            for (int i = 0; i < n; i++) a[i] = limit / n + (i < limit % n ? 1 : 0);
            return a;
        }

        String name() {
            return label;
        }

        boolean admit(long t, int gw) {
            int x = win(t);
            if (w[gw] != x) {
                w[gw] = x;
                count[gw] = 0;
            }
            if (count[gw] >= perGw[gw]) return false;
            count[gw]++;
            return true;
        }
    }

    enum OnFailure { OPEN, CLOSED, LOCAL }

    /**
     * Contador central (Redis): INCR na chave do minuto, com EXPIRE. Uma ida e volta por requisição.
     * Entre {@code downFrom} e {@code downTo} o central está fora, e o gateway segue {@code onFailure}.
     */
    static final class Central extends Sim.Limiter {
        final int limit;
        final Map<Integer, Integer> counter = new HashMap<>();
        long downFrom = -1, downTo = -1;
        OnFailure onFailure = OnFailure.OPEN;
        LocalSplit fallback;
        String label = "central, INCR atômico";

        Central(int limit) {
            this.limit = limit;
        }

        Central outage(long from, long to, OnFailure f, int n) {
            downFrom = from;
            downTo = to;
            onFailure = f;
            fallback = new LocalSplit(limit, n);
            label = switch (f) {
                case OPEN -> "central fora: fail-open";
                case CLOSED -> "central fora: fail-closed";
                case LOCAL -> "central fora: cai para L/N local";
            };
            return this;
        }

        String name() {
            return label;
        }

        boolean admit(long t, int gw) {
            calls++;
            blocking = 1;
            if (t >= downFrom && t < downTo) {
                return switch (onFailure) {
                    case OPEN -> true;
                    case CLOSED -> false;
                    case LOCAL -> fallback.admit(t, gw);
                };
            }
            int v = counter.merge(win(t), 1, Integer::sum);
            return v <= limit;
        }
    }

    /**
     * Sincronização assíncrona: cada gateway conta localmente e, a cada T ms, soma o delta no central e
     * lê o total. Admite se total conhecido + não enviado &lt; L. Com {@code scale}, o não enviado conta
     * N vezes (supõe que os outros gateways viram o mesmo).
     */
    static final class AsyncDelta extends Sim.Limiter {
        final int limit, n;
        final long period;
        final boolean scale;
        final long[] nextSync;
        final int[] w;
        final long[] known, unsynced;
        final Map<Integer, Long> central = new HashMap<>();

        AsyncDelta(int limit, int n, long periodMs, boolean scale) {
            this.limit = limit;
            this.n = n;
            this.period = periodMs;
            this.scale = scale;
            nextSync = new long[n];
            w = new int[n];
            known = new long[n];
            unsynced = new long[n];
            for (int g = 0; g < n; g++) nextSync[g] = periodMs * (g + 1) / n; // fases espalhadas
        }

        String name() {
            return (scale ? "assíncrono ×N, T = " : "assíncrono, T = ") + period + " ms";
        }

        void advance(long t) {
            while (true) {
                int g = -1;
                long best = Long.MAX_VALUE;
                for (int i = 0; i < n; i++) {
                    if (nextSync[i] < best) {
                        best = nextSync[i];
                        g = i;
                    }
                }
                if (best > t) return;
                sync(g, best);
                nextSync[g] += period;
            }
        }

        void sync(int g, long s) {
            calls++;
            central.merge(w[g], unsynced[g], Long::sum);
            unsynced[g] = 0;
            w[g] = win(s);
            known[g] = central.getOrDefault(w[g], 0L);
        }

        boolean admit(long t, int gw) {
            advance(t);
            int x = win(t);
            if (w[gw] != x) {
                central.merge(w[gw], unsynced[gw], Long::sum);
                unsynced[gw] = 0;
                w[gw] = x;
                known[gw] = 0; // novo minuto: ainda não sabe nada
            }
            long est = known[gw] + (scale ? unsynced[gw] * n : unsynced[gw]);
            if (est >= limit) return false;
            unsynced[gw]++;
            return true;
        }
    }

    /**
     * Cotas (leases): o gateway pega lotes de B fichas do central (DECRBY atômico) e gasta localmente.
     * Fichas não usadas em {@code ttl} ms voltam ao central. Central vazio: o gateway não pergunta de
     * novo por 1 s.
     */
    static final class Lease extends Sim.Limiter {
        final int limit, batch;
        final long ttl;
        final int[] tokens, w;
        final long[] granted, emptyUntil;
        final Map<Integer, Long> remaining = new HashMap<>();
        long downFrom = -1, downTo = -1;
        LocalSplit fallback;

        Lease(int limit, int n, int batch, long ttlMs) {
            this.limit = limit;
            this.batch = batch;
            this.ttl = ttlMs;
            tokens = new int[n];
            w = new int[n];
            granted = new long[n];
            emptyUntil = new long[n];
        }

        Lease outage(long from, long to, int n) {
            downFrom = from;
            downTo = to;
            fallback = new LocalSplit(limit, n);
            return this;
        }

        String name() {
            return "cotas de " + batch + " fichas";
        }

        long rem(int x) {
            return remaining.computeIfAbsent(x, k -> (long) limit);
        }

        boolean down(long t) {
            return t >= downFrom && t < downTo;
        }

        void advance(long t) {
            for (int g = 0; g < tokens.length; g++) {
                if (tokens[g] > 0 && t - granted[g] > ttl && !down(t)) {
                    calls++;
                    if (w[g] == win(t)) remaining.put(w[g], rem(w[g]) + tokens[g]);
                    tokens[g] = 0;
                }
            }
        }

        boolean admit(long t, int gw) {
            advance(t);
            int x = win(t);
            if (w[gw] != x) {
                w[gw] = x;
                tokens[gw] = 0;
                emptyUntil[gw] = 0;
            }
            if (tokens[gw] > 0) {
                tokens[gw]--;
                return true;
            }
            if (down(t)) return fallback.admit(t, gw);
            if (t < emptyUntil[gw]) return false;
            calls++;
            blocking = 1;
            long r = rem(x);
            int grant = (int) Math.min(batch, r);
            remaining.put(x, r - grant);
            if (grant == 0) {
                emptyUntil[gw] = t + 1000;
                return false;
            }
            tokens[gw] = grant - 1;
            granted[gw] = t;
            return true;
        }
    }
}
