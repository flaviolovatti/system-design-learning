package systemdesign.casestudies.gameserver;

import java.util.Arrays;
import java.util.Random;

/**
 * Cenário 1: lockstep peer-to-peer.
 *
 * <p>Cada peer manda seu comando do tick k para todos os outros; o tick k só roda quando os comandos de todos
 * chegaram e não antes de {@code k·T + atraso de entrada}. Pacotes levam os últimos comandos de novo, então um
 * pacote perdido é recuperado pelo seguinte, um tick depois. A dessincronização usa uma física caótica
 * (n corpos) calculada com {@code a*b+c} num peer e com {@code Math.fma} no outro.
 */
final class Lockstep {

    private Lockstep() {
    }

    record Result(double feltMean, double feltP99, double lateTickPct) {
    }

    /** Atrasos de ida entre pares de peers: 10–50 ms, simétricos; {@code bad} soma ms em todos os pares do peer 0. */
    static double[][] bases(int n, long seed, double bad) {
        Random r = new Random(seed);
        double[][] b = new double[n][n];
        for (int i = 0; i < n; i++)
            for (int j = i + 1; j < n; j++) {
                double d = 10 + 40 * r.nextDouble() + (i == 0 ? bad : 0);
                b[i][j] = d;
                b[j][i] = d;
            }
        return b;
    }

    static Result run(double[][] base, double tickMs, double inputDelayMs, int ticks, double loss, long seed) {
        Random r = new Random(seed);
        int n = base.length;
        double prev = 0;
        double[] felt = new double[ticks];
        int late = 0;
        for (int k = 0; k < ticks; k++) {
            double sched = k * tickMs + inputDelayMs;
            double arrMax = 0;
            for (int p = 0; p < n; p++)
                for (int q = 0; q < n; q++) {
                    if (p == q) continue;
                    int extra = 0;
                    double arr;
                    while (true) {
                        double d = base[p][q] + 10 * r.nextDouble() + (r.nextDouble() < 0.01 ? 80 : 0);
                        if (r.nextDouble() >= loss) { arr = (k + extra) * tickMs + d; break; }
                        extra++; // o próximo pacote traz o comando de novo
                    }
                    arrMax = Math.max(arrMax, arr);
                }
            double exec = Math.max(Math.max(sched, prev), arrMax);
            if (exec > sched + 1e-9) late++; // rodou depois do planejado: a tela congelou esperando alguém
            felt[k] = exec - k * tickMs;
            prev = exec;
        }
        double mean = Arrays.stream(felt).average().orElse(0);
        double[] s = felt.clone();
        Arrays.sort(s);
        return new Result(mean, s[(int) Math.ceil(0.99 * ticks) - 1], (double) late / ticks);
    }

    record Desync(int firstBitTick, int detectedTick, int mmTick, int meterTick, double finalDiff) {
    }

    /** Dois peers rodam a mesma física; um com a*b+c (dois arredondamentos), o outro com fma (um só). */
    static Desync desync(int ticks, int checksumEvery) {
        int n = 5;
        double[][] a = init(n), b = init(n);
        int first = -1, mm = -1, meter = -1, detected = -1;
        double diff = 0;
        for (int t = 1; t <= ticks; t++) {
            step(a, false);
            step(b, true);
            diff = 0;
            boolean bits = false;
            for (int i = 0; i < n; i++) {
                diff = Math.max(diff, Math.hypot(a[i][0] - b[i][0], a[i][1] - b[i][1]));
                if (a[i][0] != b[i][0] || a[i][1] != b[i][1]) bits = true;
            }
            if (bits && first < 0) first = t;
            if (diff > 0.001 && mm < 0) mm = t;
            if (diff > 1 && meter < 0) meter = t;
            if (detected < 0 && t % checksumEvery == 0 && checksum(a) != checksum(b)) detected = t;
        }
        return new Desync(first, detected, mm, meter, diff);
    }

    private static double[][] init(int n) {
        Random r = new Random(99);
        double[][] s = new double[n][4];
        for (int i = 0; i < n; i++) {
            s[i][0] = -5 + 10 * r.nextDouble();
            s[i][1] = -5 + 10 * r.nextDouble();
            s[i][2] = -1 + 2 * r.nextDouble();
            s[i][3] = -1 + 2 * r.nextDouble();
        }
        return s;
    }

    private static void step(double[][] s, boolean fma) {
        double dt = 1.0 / 60, g = 20, eps = 0.05;
        int n = s.length;
        double[] ax = new double[n], ay = new double[n];
        for (int i = 0; i < n; i++)
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                double dx = s[j][0] - s[i][0], dy = s[j][1] - s[i][1];
                double r2 = dx * dx + dy * dy + eps;
                double inv = g / (r2 * Math.sqrt(r2));
                ax[i] += dx * inv;
                ay[i] += dy * inv;
            }
        for (int i = 0; i < n; i++) {
            if (fma) {
                s[i][2] = Math.fma(ax[i], dt, s[i][2]);
                s[i][3] = Math.fma(ay[i], dt, s[i][3]);
                s[i][0] = Math.fma(s[i][2], dt, s[i][0]);
                s[i][1] = Math.fma(s[i][3], dt, s[i][1]);
            } else {
                s[i][2] = ax[i] * dt + s[i][2];
                s[i][3] = ay[i] * dt + s[i][3];
                s[i][0] = s[i][2] * dt + s[i][0];
                s[i][1] = s[i][3] * dt + s[i][1];
            }
            // caixa 20 × 20 m com rebote, para os corpos não fugirem
            for (int c = 0; c < 2; c++)
                if (Math.abs(s[i][c]) > 10) { s[i][c] = Math.copySign(20, s[i][c]) - s[i][c]; s[i][c + 2] = -s[i][c + 2]; }
        }
    }

    private static long checksum(double[][] s) {
        long h = 1125899906842597L;
        for (double[] b : s) for (int c = 0; c < 2; c++) h = 31 * h + Double.doubleToLongBits(b[c]);
        return h;
    }
}
