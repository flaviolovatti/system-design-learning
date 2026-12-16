package systemdesign.partitioning.snapshot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Chandy-Lamport aplicado a um fluxo de dados, no estilo dos checkpoints do Flink.
 *
 * <p>Duas fontes (S1, S2) mandam registros por canais com buffer limitado para um operador J que soma os
 * valores de cada fonte. No instante do checkpoint, cada fonte grava seu offset e injeta uma barreira
 * (o marcador) no canal. Duas formas de o operador tratar as barreiras:
 * <ul>
 *   <li><b>alinhado</b>: ao ler a barreira de um canal, J para de ler aquele canal até ler a barreira do
 *       outro; só então grava o estado. Nada em voo precisa ser gravado, mas o canal parado espera;</li>
 *   <li><b>não alinhado</b>: a barreira passa à frente dos registros no buffer; J grava o estado na hora e
 *       guarda junto os registros que estavam em voo, exatamente o "estado do canal" do Chandy-Lamport.</li>
 * </ul>
 * Também simula uma queda depois do checkpoint e a volta a ele. Passo de 1 µs, sem sorteio.
 */
final class Barriers {

    enum Recovery { NONE, RESTORE, RESTORE_DROP_INFLIGHT, RESTORE_REWIND_ZERO, RESTART_FROM_SCRATCH }

    record Options(int bufferCap, int period1Us, int period2Us, int serviceUs, boolean aligned,
                   long checkpointAtUs, int n1, int n2, long crashAtUs, Recovery recovery) { }

    record Result(boolean checkpointDone, double durationMs, int inflightSaved, int maxWaitingBlocked,
                  double maxLatencyS1BeforeMs, double maxLatencyS1DuringMs, long sum, long expected,
                  int processed, int produced, double endMs) {
        int redone() { return processed - produced; }
    }

    static long value(int offset) {
        return offset % 10 + 1;
    }

    static long expected(int n1, int n2) {
        long s = 0;
        for (int i = 0; i < n1; i++) s += value(i);
        for (int i = 0; i < n2; i++) s += value(i);
        return s;
    }

    private static final int BARRIER = -1;

    static Result run(Options o) {
        int[] total = {o.n1(), o.n2()};
        int[] period = {o.period1Us(), o.period2Us()};
        @SuppressWarnings("unchecked")
        ArrayDeque<long[]>[] ch = new ArrayDeque[] {new ArrayDeque<long[]>(), new ArrayDeque<long[]>()}; // {offset, tEnq}
        int[] offset = new int[2];
        long[] nextEmit = new long[2];
        long[] sum = new long[2];
        boolean[] blocked = new boolean[2];
        int barriersSeen = 0;
        int rr = 0;
        long busyUntil = 0;
        int processed = 0;

        boolean ckptStarted = false, ckptDone = false;
        long ckptDoneAt = -1;
        int[] snapOffset = new int[2];
        long[] snapSum = new long[2];
        List<List<long[]>> inflight = List.of(new ArrayList<>(), new ArrayList<>());
        int maxWaiting = 0;
        long maxLatBefore = 0, maxLatDuring = 0;
        boolean crashed = false;
        long t = 0;
        long hardStop = 10_000_000; // 10 s simulados: proteção

        for (; t < hardStop; t++) {
            // queda e recuperação
            if (!crashed && o.recovery() != Recovery.NONE && t == o.crashAtUs()) {
                crashed = true;
                ch[0].clear(); ch[1].clear();
                blocked[0] = blocked[1] = false;
                barriersSeen = 0;
                busyUntil = t;
                switch (o.recovery()) {
                    case RESTORE, RESTORE_DROP_INFLIGHT, RESTORE_REWIND_ZERO -> {
                        sum[0] = snapSum[0]; sum[1] = snapSum[1];
                        for (int k = 0; k < 2; k++) {
                            offset[k] = o.recovery() == Recovery.RESTORE_REWIND_ZERO ? 0 : snapOffset[k];
                            nextEmit[k] = t;
                            if (o.recovery() == Recovery.RESTORE) for (long[] r : inflight.get(k)) ch[k].addLast(new long[] {r[0], t});
                        }
                    }
                    case RESTART_FROM_SCRATCH -> {
                        sum[0] = sum[1] = 0;
                        offset[0] = offset[1] = 0;
                        nextEmit[0] = nextEmit[1] = t;
                    }
                    default -> { }
                }
            }
            // checkpoint: fontes gravam offset e injetam a barreira
            if (!ckptStarted && t == o.checkpointAtUs()) {
                ckptStarted = true;
                for (int k = 0; k < 2; k++) snapOffset[k] = offset[k];
                if (o.aligned()) {
                    for (int k = 0; k < 2; k++) ch[k].addLast(new long[] {BARRIER, t});
                } else {
                    // a barreira chega ao buffer de entrada e passa à frente: J grava estado + registros em voo
                    snapSum[0] = sum[0]; snapSum[1] = sum[1];
                    for (int k = 0; k < 2; k++) for (long[] r : ch[k]) inflight.get(k).add(r.clone());
                    ckptDone = true;
                    ckptDoneAt = t;
                }
            }
            // fontes
            for (int k = 0; k < 2; k++) {
                if (offset[k] < total[k] && t >= nextEmit[k] && ch[k].size() < o.bufferCap()) {
                    ch[k].addLast(new long[] {offset[k], t});
                    offset[k]++;
                    nextEmit[k] = Math.max(nextEmit[k] + period[k], t + 1);
                    if (nextEmit[k] < t) nextEmit[k] = t;
                }
            }
            // operador
            while (busyUntil <= t) {
                int pick = -1;
                for (int d = 0; d < 2; d++) {
                    int k = (rr + d) % 2;
                    if (!ch[k].isEmpty() && !blocked[k]) { pick = k; break; }
                }
                if (pick < 0) break;
                long[] item = ch[pick].pollFirst();
                if (item[0] == BARRIER) {
                    blocked[pick] = true;
                    barriersSeen++;
                    if (barriersSeen == 2) {
                        snapSum[0] = sum[0]; snapSum[1] = sum[1];
                        blocked[0] = blocked[1] = false;
                        ckptDone = true;
                        ckptDoneAt = t;
                    }
                    continue;
                }
                rr = (pick + 1) % 2;
                sum[pick] += value((int) item[0]);
                processed++;
                busyUntil = t + o.serviceUs();
                if (pick == 0) {
                    long lat = t - item[1];
                    if (!ckptStarted) maxLatBefore = Math.max(maxLatBefore, lat);
                    else if (!crashed && t <= o.checkpointAtUs() + 100_000) maxLatDuring = Math.max(maxLatDuring, lat);
                }
            }
            if (ckptStarted && !ckptDone && blocked[0]) maxWaiting = Math.max(maxWaiting, ch[0].size());
            if (ckptStarted && !ckptDone && blocked[1]) maxWaiting = Math.max(maxWaiting, ch[1].size());
            boolean drained = offset[0] >= total[0] && offset[1] >= total[1] && ch[0].isEmpty() && ch[1].isEmpty() && busyUntil <= t;
            if (drained && (o.recovery() == Recovery.NONE || crashed)) break;
        }
        int saved = inflight.get(0).size() + inflight.get(1).size();
        return new Result(ckptDone, ckptDone ? (ckptDoneAt - o.checkpointAtUs()) / 1000.0 : -1, saved, maxWaiting,
                maxLatBefore / 1000.0, maxLatDuring / 1000.0, sum[0] + sum[1], expected(o.n1(), o.n2()),
                processed, o.n1() + o.n2(), t / 1000.0);
    }
}
