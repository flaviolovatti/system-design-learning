package systemdesign.partitioning.multiregion;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.Random;

import static systemdesign.partitioning.multiregion.Regions.*;

/**
 * Multi-líder com replicação assíncrona, simulado evento a evento, para um contador de curtidas.
 *
 * Duas formas de guardar o contador:
 *  - LWW: cada região lê o valor local, grava valor+1 com o seu relógio e replica o VALOR. Na chegada,
 *    fica o de maior (relógio, região). Incrementos concorrentes se sobrescrevem: curtidas somem.
 *  - CRDT (G-Counter, exemplo 26): cada região só incrementa a própria parcela e replica a parcela;
 *    o merge é o máximo por região, e o total é a soma. Nada se perde, em qualquer ordem de chegada.
 *
 * Os relógios das regiões podem ter deslocamento ({@code skewMs}), como no exemplo 28.
 */
final class MultiLeader {

    record Result(long trueCount, long lwwFinal, long crdtFinal, long overwritten, boolean lwwConverged, boolean crdtConverged) {
    }

    private record Ev(double t, long seq, int region, int kind, double ts, int origin, long value, long[] slots) {
    }

    private MultiLeader() {
    }

    /**
     * {@code ratePerRegion} curtidas por segundo em cada região, por {@code seconds} segundos.
     * {@code isolated} &gt;= 0 isola essa região das outras entre {@code isoFrom} e {@code isoTo} (ms);
     * as mensagens ficam retidas e são entregues quando a rede volta.
     */
    static Result likes(double ratePerRegion, double seconds, double[] skewMs, int isolated, double isoFrom, double isoTo, long seed) {
        Random rnd = new Random(seed);
        PriorityQueue<Ev> q = new PriorityQueue<>(Comparator.comparingDouble(Ev::t).thenComparingLong(Ev::seq));
        long seq = 0;
        long total = 0;
        for (int r = 0; r < N; r++) {
            double t = 0;
            while (true) {
                t += -1000.0 / ratePerRegion * Math.log(1 - rnd.nextDouble());
                if (t > seconds * 1000) break;
                q.add(new Ev(t, seq++, r, 0, 0, 0, 0, null));
                total++;
            }
        }
        long[] val = new long[N];
        double[] ts = new double[N];
        int[] org = new int[N];
        long[][] g = new long[N][N];
        long overwritten = 0;
        while (!q.isEmpty()) {
            Ev e = q.poll();
            int r = e.region();
            if (e.kind() == 0) {                                   // incremento local
                long nv = val[r] + 1;
                double nts = e.t() + skewMs[r];
                val[r] = nv; ts[r] = nts; org[r] = r;
                g[r][r]++;
                long[] slots = g[r].clone();
                for (int s = 0; s < N; s++) {
                    if (s == r) continue;
                    double arrive = e.t() + replicationDelay(r, s, rnd);
                    if (isolated >= 0 && (r == isolated || s == isolated) && arrive > isoFrom && e.t() < isoTo) {
                        arrive = Math.max(arrive, isoTo) + replicationDelay(r, s, rnd);   // retida até a rede voltar
                    }
                    q.add(new Ev(arrive, seq++, s, 1, nts, r, nv, slots));
                }
            } else {                                               // chegada de uma réplica
                if (e.ts() > ts[r] || (e.ts() == ts[r] && e.origin() > org[r])) {
                    if (e.value() <= val[r]) overwritten++;        // um valor que não contava as curtidas daqui venceu
                    val[r] = e.value(); ts[r] = e.ts(); org[r] = e.origin();
                }
                for (int s = 0; s < N; s++) g[r][s] = Math.max(g[r][s], e.slots()[s]);
            }
        }
        boolean lwwConv = val[0] == val[1] && val[1] == val[2];
        long[] sums = new long[N];
        for (int r = 0; r < N; r++) for (int s = 0; s < N; s++) sums[r] += g[r][s];
        boolean crdtConv = sums[0] == sums[1] && sums[1] == sums[2];
        return new Result(total, val[0], sums[0], overwritten, lwwConv, crdtConv);
    }

    /**
     * Cadastro com nome único verificado só na região local. Cada par (a, b) tenta o mesmo nome
     * em duas regiões com {@code gapMs} de diferença. Devolve quantos nomes ficaram com dois donos.
     */
    static int duplicateUsernames(int pairs, double maxGapMs, long seed) {
        Random rnd = new Random(seed);
        int dup = 0;
        for (int i = 0; i < pairs; i++) {
            int a = rnd.nextInt(N), b = (a + 1 + rnd.nextInt(N - 1)) % N;
            double gap = maxGapMs * rnd.nextDouble();
            // o segundo cadastro só é recusado se a cópia do primeiro já chegou à região dele
            if (gap < replicationDelay(a, b, rnd)) dup++;
        }
        return dup;
    }

    /** Fração de leituras em {@code to} que ainda veem o valor antigo {@code afterMs} depois de uma escrita em {@code from}. */
    static double staleFraction(int from, int to, double afterMs, int samples, long seed) {
        Random rnd = new Random(seed);
        int stale = 0;
        for (int i = 0; i < samples; i++) if (afterMs < replicationDelay(from, to, rnd)) stale++;
        return (double) stale / samples;
    }
}
