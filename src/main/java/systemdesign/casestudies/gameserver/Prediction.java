package systemdesign.casestudies.gameserver;

import java.util.Arrays;
import java.util.Random;

/**
 * Cenário 2: predição no cliente e reconciliação.
 *
 * <p>Cliente e servidor rodam a 60 Hz. A cada tick o cliente lê o comando (−1, 0 ou +1), prevê a própria
 * posição e manda o pacote com o número de sequência e os últimos {@code redundancy} comandos. O servidor aplica
 * os comandos em ordem; um comando que não chegou até um mais novo ser aplicado vira "parado" (0). A cada 3
 * ticks (20 Hz) o servidor manda {último comando aplicado, posição}. O cliente recoloca a posição do servidor e
 * reaplica os comandos que o servidor ainda não viu; se o resultado difere da previsão, houve uma correção.
 */
final class Prediction {

    static final double T = 1000.0 / 60;
    static final double SPEED = 6; // m/s
    static final int TICKS = 7200; // 120 s
    static final int SNAP_EVERY = 3;

    private Prediction() {
    }

    record Result(double latMean, double latP95, int corrections, double corrMeanCm, double corrMaxCm) {
        double perMinute() { return corrections / (TICKS * T / 60000); }
    }

    static Result run(double oneWay, double jitter, double loss, int redundancy, long seed) {
        Random r = new Random(seed);
        int[] in = new int[TICKS];
        int cur = 0;
        for (int t = 0; t < TICKS; t++) {
            if (r.nextDouble() < 0.05) cur = r.nextInt(3) - 1;
            in[t] = cur;
        }
        double[] pkt = new double[TICKS];
        for (int t = 0; t < TICKS; t++) pkt[t] = r.nextDouble() < loss ? Double.POSITIVE_INFINITY : t * T + oneWay + jitter * (2 * r.nextDouble() - 1);
        int ns = TICKS / SNAP_EVERY;
        int[] sAck = new int[ns];
        double[] sPos = new double[ns], sArr = new double[ns];
        double dt = T / 1000;

        // servidor
        int last = -1;
        double pos = 0;
        for (int t = 0; t < TICKS; t++) {
            double now = t * T;
            int newest = last;
            for (int q = last + 1; q < t; q++) if (pkt[q] <= now) newest = q;
            for (int q = last + 1; q <= newest; q++) {
                boolean known = false;
                for (int j = q; j < Math.min(TICKS, q + redundancy); j++) if (pkt[j] <= now) { known = true; break; }
                if (known) pos += in[q] * SPEED * dt;
            }
            last = newest;
            if (t % SNAP_EVERY == 0) {
                int i = t / SNAP_EVERY;
                sAck[i] = last;
                sPos[i] = pos;
                sArr[i] = r.nextDouble() < loss ? Double.POSITIVE_INFINITY : now + oneWay + jitter * (2 * r.nextDouble() - 1);
            }
        }

        // cliente com predição
        double pred = 0;
        int best = -1, corr = 0;
        double corrSum = 0, corrMax = 0;
        boolean[] used = new boolean[ns];
        for (int t = 0; t < TICKS; t++) {
            double now = t * T;
            int pick = -1;
            for (int i = Math.max(0, t / SNAP_EVERY - 12); i <= t / SNAP_EVERY && i < ns; i++)
                if (!used[i] && sArr[i] <= now) { used[i] = true; if (sAck[i] > best && (pick < 0 || sAck[i] > sAck[pick])) pick = i; }
            if (pick >= 0) {
                best = sAck[pick];
                double rec = sPos[pick];
                for (int q = best + 1; q < t; q++) rec += in[q] * SPEED * dt;
                double d = Math.abs(rec - pred);
                if (d > 1e-9) { corr++; corrSum += d; corrMax = Math.max(corrMax, d); }
                pred = rec;
            }
            pred += in[t] * SPEED * dt;
        }

        // sem predição: quanto tempo até o comando aparecer na tela (primeiro snapshot com ack ≥ q)
        Integer[] order = new Integer[ns];
        for (int i = 0; i < ns; i++) order[i] = i;
        Arrays.sort(order, (x, y) -> Double.compare(sArr[x], sArr[y]) != 0 ? Double.compare(sArr[x], sArr[y]) : Integer.compare(x, y));
        double[] seen = new double[TICKS];
        Arrays.fill(seen, Double.NaN);
        int done = 0;
        for (int i : order) {
            if (Double.isInfinite(sArr[i])) break;
            for (int q = done; q <= sAck[i]; q++) seen[q] = sArr[i];
            done = Math.max(done, sAck[i] + 1);
        }
        double[] lat = new double[TICKS];
        int m = 0;
        for (int q = 1; q < TICKS; q++) if (in[q] != in[q - 1] && !Double.isNaN(seen[q])) lat[m++] = Math.ceil(seen[q] / T) * T - q * T;
        double[] l = Arrays.copyOf(lat, m);
        Arrays.sort(l);
        double mean = Arrays.stream(l).average().orElse(0);
        return new Result(mean, l[(int) Math.ceil(0.95 * m) - 1], corr, corr == 0 ? 0 : 100 * corrSum / corr, 100 * corrMax);
    }
}
