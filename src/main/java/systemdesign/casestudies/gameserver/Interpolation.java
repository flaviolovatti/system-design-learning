package systemdesign.casestudies.gameserver;

import java.util.Random;

/**
 * Cenário 3: como o cliente desenha um jogador remoto.
 *
 * <p>O jogador anda a 5 m/s e muda de direção a intervalos sorteados (0,3–1,2 s andando, 0,15–0,4 s esquivando). O servidor manda snapshots a 20 Hz; a rede tem
 * 50 ms ± 15 ms de ida e 2% de perda. O cliente desenha a 60 Hz de quatro jeitos: o último snapshot, interpolação
 * com 100 ms ou 50 ms de buffer, e extrapolação (dead reckoning) até o instante atual.
 */
final class Interpolation {

    static final double SNAP = 50, ONE_WAY = 50, JITTER = 15, SPEED = 5, END = 62_000;
    static final double JUMP = 0.2; // m entre quadros; andando a 5 m/s, um quadro normal anda 0,083 m

    private final double[] segT, segX, segY, segVx, segVy;
    private final int nseg;
    private final double[] sx, sy, svx, svy, arr;
    private final int ns;

    Interpolation(double loss, long seed, double minDur, double maxDur) {
        Random r = new Random(seed);
        int cap = (int) ((END + 2000) / minDur) + 2;
        double[] t = new double[cap], x = new double[cap], y = new double[cap], vx = new double[cap], vy = new double[cap];
        int k = 0;
        double tt = 0, px = 0, py = 0;
        while (tt < END + 2000) {
            double ang = 2 * Math.PI * r.nextDouble();
            t[k] = tt; x[k] = px; y[k] = py; vx[k] = SPEED * Math.cos(ang); vy[k] = SPEED * Math.sin(ang);
            double dur = minDur + (maxDur - minDur) * r.nextDouble();
            px += vx[k] * dur / 1000; py += vy[k] * dur / 1000; tt += dur; k++;
        }
        segT = t; segX = x; segY = y; segVx = vx; segVy = vy; nseg = k;
        ns = (int) (END / SNAP) + 1;
        sx = new double[ns]; sy = new double[ns]; svx = new double[ns]; svy = new double[ns]; arr = new double[ns];
        for (int i = 0; i < ns; i++) {
            double s = i * SNAP;
            int g = seg(s);
            sx[i] = px(g, s); sy[i] = py(g, s); svx[i] = segVx[g]; svy[i] = segVy[g];
            arr[i] = r.nextDouble() < loss ? Double.POSITIVE_INFINITY : s + ONE_WAY + JITTER * (2 * r.nextDouble() - 1);
        }
    }

    private int seg(double t) {
        int lo = 0, hi = nseg - 1;
        while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (segT[m] <= t) lo = m; else hi = m - 1; }
        return lo;
    }

    private double px(int g, double t) { return segX[g] + segVx[g] * (t - segT[g]) / 1000; }

    private double py(int g, double t) { return segY[g] + segVy[g] * (t - segT[g]) / 1000; }

    record Result(double ageMs, double errRepresented, double errNow, double jumpPct, double starvedPct) {
    }

    /** mode 0 = último snapshot, 1 = interpolação com {@code buffer}, 2 = extrapolação. */
    Result run(int mode, double buffer) {
        double ageSum = 0, eRep = 0, eNow = 0, prevX = Double.NaN, prevY = 0;
        int frames = 0, jumps = 0, starved = 0;
        for (double t = 2000; t < END; t += 1000.0 / 60) {
            int hiIdx = Math.min(ns - 1, (int) (t / SNAP));
            int latest = -1;
            for (int i = hiIdx; i >= Math.max(0, hiIdx - 40); i--) if (arr[i] <= t) { latest = i; break; }
            double shX, shY, rep;
            if (mode == 0) {
                shX = sx[latest]; shY = sy[latest]; rep = latest * SNAP;
            } else if (mode == 2) {
                double dtS = (t - latest * SNAP) / 1000;
                shX = sx[latest] + svx[latest] * dtS; shY = sy[latest] + svy[latest] * dtS; rep = t;
            } else {
                rep = t - ONE_WAY - buffer;
                int a = -1, b = -1;
                for (int i = Math.min(hiIdx, (int) (rep / SNAP)); i >= Math.max(0, hiIdx - 40); i--) if (arr[i] <= t) { a = i; break; }
                for (int i = (int) Math.ceil(rep / SNAP); i <= hiIdx; i++) if (arr[i] <= t) { b = i; break; }
                if (a >= 0 && b >= 0 && b > a) {
                    double f = (rep - a * SNAP) / ((b - a) * SNAP);
                    shX = sx[a] + (sx[b] - sx[a]) * f; shY = sy[a] + (sy[b] - sy[a]) * f;
                } else if (a >= 0 && b == a) {
                    shX = sx[a]; shY = sy[a];
                } else { // buffer vazio: extrapola a partir do último que chegou
                    starved++;
                    double dtS = (rep - latest * SNAP) / 1000;
                    shX = sx[latest] + svx[latest] * dtS; shY = sy[latest] + svy[latest] * dtS;
                }
            }
            int gr = seg(rep), gn = seg(t);
            eRep += Math.hypot(shX - px(gr, rep), shY - py(gr, rep));
            eNow += Math.hypot(shX - px(gn, t), shY - py(gn, t));
            ageSum += t - rep;
            if (!Double.isNaN(prevX) && Math.hypot(shX - prevX, shY - prevY) > JUMP) jumps++;
            prevX = shX; prevY = shY;
            frames++;
        }
        return new Result(ageSum / frames, eRep / frames, eNow / frames, (double) jumps / frames, (double) starved / frames);
    }
}
