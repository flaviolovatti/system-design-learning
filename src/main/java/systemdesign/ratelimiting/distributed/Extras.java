package systemdesign.ratelimiting.distributed;

import static systemdesign.common.Console.title;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import systemdesign.ratelimiting.distributed.Limiters.AsyncDelta;
import systemdesign.ratelimiting.distributed.Limiters.Central;
import systemdesign.ratelimiting.distributed.Limiters.Lease;
import systemdesign.ratelimiting.distributed.Limiters.LocalSplit;
import systemdesign.ratelimiting.distributed.Sim.Lb;
import systemdesign.ratelimiting.distributed.Sim.Result;
import systemdesign.ratelimiting.distributed.Sim.Rtt;

/** Cenários 6 a 9: algoritmo no central (GCRA), chave quente, limites em camadas e várias regiões. */
final class Extras {

    private Extras() {
    }

    static final int L = DistributedRateLimitDemo.L;

    // 6 -----------------------------------------------------------------------------------------
    interface Algo {
        String name();
        boolean admit(long t);
        String memory();
    }

    static final class Fixed implements Algo {
        final Map<Long, Integer> c = new HashMap<>();
        public String name() { return "janela fixa (INCR + EXPIRE)"; }
        public String memory() { return "1 contador + TTL"; }
        public boolean admit(long t) { return c.merge(t / Sim.WINDOW, 1, Integer::sum) <= L; }
    }

    static final class SlidingCounter implements Algo {
        final Map<Long, Integer> c = new HashMap<>();
        public String name() { return "janela deslizante (2 contadores)"; }
        public String memory() { return "2 contadores"; }
        public boolean admit(long t) {
            long w = t / Sim.WINDOW;
            double frac = (double) (t % Sim.WINDOW) / Sim.WINDOW;
            double est = c.getOrDefault(w - 1, 0) * (1 - frac) + c.getOrDefault(w, 0);
            if (est >= L) return false;
            c.merge(w, 1, Integer::sum);
            return true;
        }
    }

    static final class SlidingLog implements Algo {
        final ArrayDeque<Long> log = new ArrayDeque<>();
        public String name() { return "log deslizante (ZSET)"; }
        public String memory() { return "até 1.000 timestamps"; }
        public boolean admit(long t) {
            while (!log.isEmpty() && log.peekFirst() <= t - Sim.WINDOW) log.pollFirst();
            if (log.size() >= L) return false;
            log.addLast(t);
            return true;
        }
    }

    /** GCRA: guarda só o TAT (theoretical arrival time). T = 60 ms por requisição, rajada de 100. */
    static final class Gcra implements Algo {
        static final long T = Sim.WINDOW / L;
        static final long TAU = 99 * T;
        long tat = 0;
        public String name() { return "GCRA (T = 60 ms, rajada 100)"; }
        public String memory() { return "1 timestamp (TAT)"; }
        public boolean admit(long t) {
            long tt = Math.max(tat, t);
            if (tt - t > TAU) return false;
            tat = tt + T;
            return true;
        }
    }

    /** O mesmo limite como balde de fichas: capacidade 100, 1.000 fichas por minuto. */
    static final class Bucket implements Algo {
        double tokens = 100;
        long last = 0;
        public String name() { return "balde de fichas (100, 1.000/min)"; }
        public String memory() { return "fichas + último instante"; }
        public boolean admit(long t) {
            tokens = Math.min(100, tokens + (t - last) * (double) L / Sim.WINDOW);
            last = t;
            if (tokens < 1 - 1e-9) return false;
            tokens -= 1;
            return true;
        }
    }

    static long maxIn(long[] acc, int n, long span) {
        long best = 0;
        int j = 0;
        for (int i = 0; i < n; i++) {
            while (acc[i] - acc[j] >= span) j++;
            best = Math.max(best, i - j + 1);
        }
        return best;
    }

    static void algorithms() {
        title("6. O algoritmo dentro do central: janela fixa × deslizante × GCRA");
        System.out.println("Um gateway só, para isolar o algoritmo. Todos são um script Lua de poucas linhas no Redis.");
        long[] boundary = Sim.concat(Sim.even(1000, 59_000, 60_000), Sim.even(1000, 60_000, 61_000));
        long[] steady = Sim.poisson(new Random(61), 3000, 0, 5 * Sim.WINDOW);
        long[] idle = Sim.concat(Sim.even(3000, 120_000, 123_000));
        System.out.println();
        System.out.println("  algoritmo                         ------ rajada na virada do minuto ------   3.000/min por 5 min    estado por chave");
        System.out.println("                                    aceitas   máx. em 60 s   máx. em 1 s      aceitas/min  máx. 60 s");
        for (int k = 0; k < 5; k++) {
            long[] a = run(algo(k), boundary);
            long[] b = run(algo(k), steady);
            Algo name = algo(k);
            System.out.printf("  %-33s %7d   %12d   %11d      %11.1f  %9d    %s%n", name.name(), a.length,
                    maxIn(a, a.length, Sim.WINDOW), maxIn(a, a.length, 1000), b.length / 5.0,
                    maxIn(b, b.length, Sim.WINDOW), name.memory());
        }
        long[] g = run(new Gcra(), idle), tb = run(new Bucket(), idle);
        System.out.printf("%nRajada de 3.000 em 3 s depois de 2 minutos parado: GCRA aceita %d, balde de fichas aceita %d (as mesmas, %s).%n",
                g.length, tb.length, Arrays.equals(g, tb) ? "decisão por decisão" : "mas não idênticas");
        System.out.println("A janela fixa deixa passar 2.000 em 2 s na virada; o GCRA guarda um número só e limita a rajada a 100.");
    }

    static Algo algo(int k) {
        return switch (k) {
            case 0 -> new Fixed();
            case 1 -> new SlidingCounter();
            case 2 -> new SlidingLog();
            case 3 -> new Gcra();
            default -> new Bucket();
        };
    }

    static long[] run(Algo a, long[] t) {
        long[] acc = new long[t.length];
        int n = 0;
        for (long x : t) if (a.admit(x)) acc[n++] = x;
        return Arrays.copyOf(acc, n);
    }

    // 7 -----------------------------------------------------------------------------------------
    static final class Sharded extends Sim.Limiter {
        final int limit, k;
        final Random r = new Random(71);
        final Map<Long, int[]> c = new HashMap<>();
        final long[][] opsPerSec;

        Sharded(int limit, int k, int seconds) {
            this.limit = limit;
            this.k = k;
            opsPerSec = new long[k][seconds];
        }

        String name() { return k + " subcontadores (chave:0.." + (k - 1) + ")"; }

        boolean admit(long t, int gw) {
            int s = r.nextInt(k);
            calls++;
            blocking = 1;
            opsPerSec[s][(int) (t / 1000)]++;
            int[] cs = c.computeIfAbsent(t / Sim.WINDOW, x -> new int[k]);
            return ++cs[s] <= limit / k;
        }

        long peak() {
            long p = 0;
            for (long[] a : opsPerSec) for (long v : a) p = Math.max(p, v);
            return p;
        }
    }

    /** Roda as quatro estratégias com o cliente a {@code rate} req/s; devolve resultado e pico de ops/s no shard. */
    static Object[][] hot(int rate, int big, int seconds) {
        long[] t = Sim.even(rate * seconds, 0, seconds * 1000L);
        int[] gw = Sim.assign(new Random(72), t.length, 8, Lb.RANDOM, 0, null);
        Object[][] out = new Object[4][];
        Result rc = Sim.run(new Central(big), t, gw, big, (r, g) -> 0, 1);
        long[] perSec = new long[seconds];
        for (long x : t) perSec[(int) (x / 1000)]++;
        out[0] = new Object[] {rc, Arrays.stream(perSec).max().orElse(0)};
        int row = 1;
        for (int k : new int[] {4, 16}) {
            Sharded s = new Sharded(big, k, seconds);
            out[row++] = new Object[] {Sim.run(s, t, gw, big, (r, g) -> 0, 1), s.peak()};
        }
        Lease lease = new Lease(big, 8, 1000, 2000);
        long[] leaseOps = new long[seconds];
        long[] before = {0};
        Sim.Limiter counting = new Sim.Limiter() {
            String name() { return "cotas de 1.000 fichas por gateway"; }
            boolean admit(long tt, int g) {
                boolean a = lease.admit(tt, g);
                leaseOps[(int) (tt / 1000)] += lease.calls - before[0];
                before[0] = lease.calls;
                calls = lease.calls;
                blocking = lease.blocking;
                return a;
            }
        };
        out[3] = new Object[] {Sim.run(counting, t, gw, big, (r, g) -> 0, 1), Arrays.stream(leaseOps).max().orElse(0)};
        return out;
    }

    static void hotKey() {
        title("7. Chave quente: um cliente enorme num shard só do Redis");
        int seconds = 120;
        int big = 2_400_000;
        long cap = 40_000;
        System.out.println("Cliente a 60.000 req/s, limite de 2.400.000 por minuto (40 mil/s), 8 gateways. Um shard do Redis aguenta 40.000 ops/s.");
        System.out.println("Toda requisição, aceita ou rejeitada, é uma operação no shard. 2 minutos de tráfego. A última coluna repete");
        System.out.println("tudo com o cliente a 39.990 req/s (99,98% do limite), onde um erro de contagem vira 429 sem motivo.");
        System.out.println();
        System.out.println("  estratégia                         aceitas/min   pico no shard mais cheio   uso do shard   sem motivo a 39.990/s");
        Object[][] a = hot(60_000, big, seconds);
        Object[][] b = hot(39_990, big, seconds);
        for (int i = 0; i < 4; i++) {
            Result r = (Result) a[i][0];
            long peak = (long) a[i][1];
            Result near = (Result) b[i][0];
            System.out.printf("  %-34s %11.0f   %20d/s   %11.1f%%   %21d%n", r.name(), (double) r.allowed() / r.allowedPerMin().length,
                    peak, 100.0 * peak / cap, near.wrong());
        }
        System.out.println();
        System.out.println("Subcontadores dividem a chave entre shards (cada um com L/K); como cada requisição sorteia o sufixo,");
        System.out.println("eles enchem quase juntos, e o que sobra num enquanto outro já recusa vira 429 sem motivo perto do limite.");
        System.out.println("As cotas resolvem a carga de outra forma: uma ida ao Redis a cada 1.000 requisições de cada gateway.");
    }

    // 8 -----------------------------------------------------------------------------------------
    static void layered() {
        title("8. Limites em camadas: usuário (1.000/min) e IP (5.000/min) atrás do mesmo NAT");
        System.out.println("20 usuários saem pelo mesmo IP. Um deles é um script a 20.000/min; os outros 19 mandam 200/min cada (3.800).");
        System.out.println("5 minutos. O certo: o script fica em 1.000/min, os 19 passam inteiros (4.800 < 5.000 no IP).");
        Random r = new Random(81);
        int users = 20;
        long run = 5 * Sim.WINDOW;
        long[][] per = new long[users][];
        per[0] = Sim.poisson(r, 20_000, 0, run);
        for (int u = 1; u < users; u++) per[u] = Sim.poisson(r, 200, 0, run);
        int total = 0;
        for (long[] p : per) total += p.length;
        long[] t = new long[total];
        int[] who = new int[total];
        Integer[] idx = new Integer[total];
        int k = 0;
        long[] tt = new long[total];
        int[] ww = new int[total];
        for (int u = 0; u < users; u++) for (long x : per[u]) { tt[k] = x; ww[k] = u; k++; }
        for (int i = 0; i < total; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Long.compare(tt[a], tt[b]));
        for (int i = 0; i < total; i++) { t[i] = tt[idx[i]]; who[i] = ww[idx[i]]; }
        System.out.println();
        System.out.println("  ordem das checagens                      script aceitas/min   os 19: aceitas/enviadas   IP consumido/min");
        for (int mode = 0; mode < 3; mode++) {
            Map<Long, int[]> userC = new HashMap<>();
            Map<Long, int[]> ipC = new HashMap<>();
            long scriptOk = 0, normalOk = 0, normalSent = 0;
            for (int i = 0; i < total; i++) {
                long w = t[i] / Sim.WINDOW;
                int[] uc = userC.computeIfAbsent(w, x -> new int[users]);
                int[] ic = ipC.computeIfAbsent(w, x -> new int[1]);
                int u = who[i];
                boolean ok;
                if (mode == 0) {          // IP primeiro: INCR no IP, depois INCR no usuário
                    ok = ++ic[0] <= 5000 && ++uc[u] <= 1000;
                } else if (mode == 1) {   // usuário primeiro
                    ok = ++uc[u] <= 1000 && ++ic[0] <= 5000;
                } else {                  // um script: checa os dois e só então incrementa os dois
                    ok = uc[u] < 1000 && ic[0] < 5000;
                    if (ok) { uc[u]++; ic[0]++; }
                }
                if (u == 0) { if (ok) scriptOk++; } else { normalSent++; if (ok) normalOk++; }
            }
            long ipUsed = 0;
            for (int[] v : ipC.values()) ipUsed += Math.min(v[0], 5000);
            String label = switch (mode) {
                case 0 -> "IP, depois usuário (gasta e para)";
                case 1 -> "usuário, depois IP (gasta e para)";
                default -> "tudo ou nada num script Lua";
            };
            System.out.printf("  %-40s %18.0f   %11d / %-9d   %16.0f%n", label, scriptOk / 5.0, normalOk, normalSent, ipUsed / 5.0);
        }
        System.out.println();
        System.out.println("Com o IP primeiro, as 19.000 rejeitadas do script ainda gastam o IP; ele se esgota em ~13 s e os 19 levam 429.");
        System.out.println("Gastar só quando todas as camadas aceitam pede as checagens no mesmo script (as chaves no mesmo shard: hash tag {ip}).");
    }

    // 9 -----------------------------------------------------------------------------------------
    static void regions() {
        title("9. Várias regiões: um limite global de 1.000/min com tráfego 70/20/10");
        System.out.println("3 regiões; entre elas, 70 ms (sa-east ↔ us-east) e 140 ms (sa-east ↔ eu-west) de ida e volta. 10 minutos.");
        double[] share = {0.7, 0.2, 0.1};
        double[] moved = {0.2, 0.7, 0.1};
        Rtt cross = (r, g) -> (g == 0 ? 0.5 : g == 1 ? 70 : 140) * Math.exp(0.2 * r.nextGaussian());
        for (double rate : new double[] {900, 3000}) {
            System.out.println();
            System.out.printf("cliente a %s/min:%n", rate == 900 ? "900" : "3.000");
            Random r = new Random(91);
            long[] t = Sim.poisson(r, rate, 0, DistributedRateLimitDemo.RUN);
            int[] gw = Sim.assign(r, t.length, 3, Lb.WEIGHTED, 0, share);
            int[] gwMoved = Sim.assign(r, t.length, 3, Lb.WEIGHTED, 0, moved);
            DistributedRateLimitDemo.header();
            DistributedRateLimitDemo.row(Sim.run(new LocalSplit(LocalSplit.splitEven(L, 3), "por região, L/3"), t, gw, L, cross, 9));
            DistributedRateLimitDemo.row(Sim.run(new LocalSplit(new int[] {700, 200, 100}, "por região, 700/200/100"), t, gw, L, cross, 9));
            DistributedRateLimitDemo.row(Sim.run(new LocalSplit(new int[] {700, 200, 100}, "700/200/100, tráfego vira 20/70/10"), t, gwMoved, L, cross, 9));
            Central c = new Central(L);
            c.label = "central na região 1";
            DistributedRateLimitDemo.row(Sim.run(c, t, gw, L, cross, 9));
            for (long T : new long[] {100, 1000}) DistributedRateLimitDemo.row(Sim.run(new AsyncDelta(L, 3, T, false), t, gw, L, cross, 9));
        }
        System.out.println();
        System.out.println("No assíncrono, a troca de deltas entre regiões fica fora do caminho da requisição: p99 extra zero.");
    }
}
