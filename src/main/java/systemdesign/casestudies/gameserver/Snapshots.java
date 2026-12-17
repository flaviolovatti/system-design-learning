package systemdesign.casestudies.gameserver;

import java.util.Random;

/**
 * Cenário 5: quantos bytes o servidor manda a cada cliente.
 *
 * <p>100 jogadores num mapa de 1 km × 1 km, 80% em cinco focos de combate. A cada 2–6 s cada jogador alterna entre
 * parado e andando (5 m/s). Snapshots a 30 Hz. Estado de uma entidade: id 2 B + posição 3 floats 12 B + direção
 * 2 B + vida 1 B + animação 1 B = 18 B; quantizado: posição 3 × 16 bits (1,5 cm em 1 km) e direção 8 bits = 12 B
 * com id. Delta: só as entidades que mudaram em relação ao último snapshot confirmado pelo cliente, com 1 B de
 * máscara de campos. Interest management: só as entidades a até 150 m.
 */
final class Snapshots {

    static final int N = 100, HZ = 30, TICKS = 60 * HZ, HEADER = 28 + 8, MTU = 1200;
    static final double MAP = 1000, AOI = 150, SPEED = 5;
    static final int ACK_TICKS = 3; // ~100 ms até o servidor saber que o cliente recebeu

    private final int[][] qx = new int[TICKS][N], qy = new int[TICKS][N], qyaw = new int[TICKS][N], anim = new int[TICKS][N];
    private final double[][] x = new double[TICKS][N], y = new double[TICKS][N];

    Snapshots(long seed) {
        Random r = new Random(seed);
        double[][] focus = new double[5][2];
        for (double[] f : focus) { f[0] = 150 + 700 * r.nextDouble(); f[1] = 150 + 700 * r.nextDouble(); }
        double[] px = new double[N], py = new double[N], ang = new double[N];
        boolean[] moving = new boolean[N];
        int[] until = new int[N];
        for (int i = 0; i < N; i++) {
            if (i < 80) { double[] f = focus[i % 5]; px[i] = f[0] + 60 * r.nextGaussian(); py[i] = f[1] + 60 * r.nextGaussian(); }
            else { px[i] = MAP * r.nextDouble(); py[i] = MAP * r.nextDouble(); }
            ang[i] = 2 * Math.PI * r.nextDouble();
            moving[i] = r.nextBoolean();
            until[i] = r.nextInt(6 * HZ);
        }
        for (int t = 0; t < TICKS; t++) {
            for (int i = 0; i < N; i++) {
                if (t >= until[i]) { moving[i] = !moving[i]; until[i] = t + 2 * HZ + r.nextInt(4 * HZ); }
                if (moving[i]) {
                    ang[i] += 0.15 * r.nextGaussian();
                    px[i] = clamp(px[i] + SPEED / HZ * Math.cos(ang[i]));
                    py[i] = clamp(py[i] + SPEED / HZ * Math.sin(ang[i]));
                }
                x[t][i] = px[i]; y[t][i] = py[i];
                qx[t][i] = (int) Math.round(px[i] / MAP * 65535);
                qy[t][i] = (int) Math.round(py[i] / MAP * 65535);
                double a = ((ang[i] % (2 * Math.PI)) + 2 * Math.PI) % (2 * Math.PI);
                qyaw[t][i] = (int) (a / (2 * Math.PI) * 256) & 255;
                anim[t][i] = moving[i] ? 1 : 0;
            }
        }
    }

    private static double clamp(double v) { return Math.max(0, Math.min(MAP, v)); }

    record Result(double bytesPerTick, double kbpsPerClient, double serverMbps, double overMtuPct, double entitiesSent) {
    }

    /** enc: 0 completo float, 1 completo quantizado, 2 delta, 3 AOI completo, 4 AOI + delta. */
    Result run(int enc, double loss, long seed) {
        Random r = new Random(seed);
        boolean delta = enc == 2 || enc == 4, aoi = enc >= 3;
        long bytes = 0, ents = 0;
        int over = 0, snaps = 0;
        int[][] recvTick = new int[N][TICKS]; // ticks recebidos por cliente (1 = recebido)
        int[] lastAcked = new int[N];
        java.util.Arrays.fill(lastAcked, -1);
        for (int t = 0; t < TICKS; t++) {
            for (int c = 0; c < N; c++) {
                // baseline: o snapshot mais novo que o cliente recebeu há pelo menos ACK_TICKS
                if (t - ACK_TICKS >= 0 && recvTick[c][t - ACK_TICKS] == 1) lastAcked[c] = t - ACK_TICKS;
                int base = delta ? lastAcked[c] : -1;
                int b = HEADER + 2;
                for (int e = 0; e < N; e++) {
                    if (aoi && e != c && Math.hypot(x[t][e] - x[t][c], y[t][e] - y[t][c]) > AOI) continue;
                    boolean inBase = base >= 0 && (!aoi || e == c || Math.hypot(x[base][e] - x[base][c], y[base][e] - y[base][c]) <= AOI);
                    int cost;
                    if (enc == 0) cost = 18;
                    else if (!delta || !inBase) cost = 12;
                    else {
                        int f = 0;
                        if (qx[t][e] != qx[base][e] || qy[t][e] != qy[base][e]) f += 6;
                        if (qyaw[t][e] != qyaw[base][e]) f += 1;
                        if (anim[t][e] != anim[base][e]) f += 1;
                        cost = f == 0 ? 0 : 2 + 1 + f;
                    }
                    if (cost > 0) ents++;
                    b += cost;
                }
                bytes += b;
                snaps++;
                if (b > MTU) over++;
                recvTick[c][t] = r.nextDouble() < loss ? 0 : 1;
            }
        }
        double perTick = (double) bytes / snaps;
        double kbps = perTick * HZ * 8 / 1000;
        return new Result(perTick, kbps, kbps * N / 1000, (double) over / snaps, (double) ents / snaps);
    }
}
