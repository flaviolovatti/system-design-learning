package systemdesign.casestudies.gameserver;

import java.util.Random;

/**
 * Cenário 4: compensação de lag.
 *
 * <p>O alvo anda de lado a 5 m/s e troca de sentido a cada 0,2–0,8 s; a hitbox tem 0,3 m de raio. O atirador vê o
 * alvo atrasado (metade do RTT + 100 ms de interpolação), mira exatamente onde o vê, com ruído de 5 cm, e o tiro
 * chega ao servidor meio RTT depois. Sem compensação o servidor testa contra a posição atual; com compensação ele
 * volta as hitboxes até o instante que o atirador viu, limitado a {@code cap} ms.
 */
final class LagComp {

    static final double INTERP = 100, SPEED = 5, RADIUS = 0.3, AIM_NOISE = 0.05;

    private final double[] segT, segX, segV;
    private final int nseg;

    LagComp(long seed) {
        Random r = new Random(seed);
        int cap = 3000;
        segT = new double[cap]; segX = new double[cap]; segV = new double[cap];
        double t = 0, x = 0, v = SPEED;
        int k = 0;
        while (t < 600_000 && k < cap) {
            segT[k] = t; segX[k] = x; segV[k] = v;
            double dur = 200 + 600 * r.nextDouble();
            x += v * dur / 1000; t += dur; v = -v; k++;
        }
        nseg = k;
    }

    double pos(double t) {
        int lo = 0, hi = nseg - 1;
        while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (segT[m] <= t) lo = m; else hi = m - 1; }
        return segX[lo] + segV[lo] * (t - segT[lo]) / 1000;
    }

    /** Fração de tiros que acertam, para um RTT do atirador. */
    double hitRate(double rtt, boolean compensate, double cap, int shots, long seed) {
        Random r = new Random(seed);
        int hits = 0;
        for (int i = 0; i < shots; i++) {
            double fire = 2000 + r.nextDouble() * 500_000;
            double aim = pos(fire - rtt / 2 - INTERP) + AIM_NOISE * r.nextGaussian();
            double arrive = fire + rtt / 2;
            double back = compensate ? Math.min(rtt + INTERP, cap) : 0;
            if (Math.abs(aim - pos(arrive - back)) <= RADIUS) hits++;
        }
        return (double) hits / shots;
    }

    /** Quanto tempo, na tela do próprio alvo, entre onde ele foi atingido e quando ele fica sabendo. */
    static double behindWallMs(double rttShooter, double rttVictim, double cap) {
        return Math.min(rttShooter + INTERP, cap) + rttVictim;
    }

    /** Vantagem de quem aparece na quina: o que fica parado só o vê depois desse tempo. */
    static double peekerAdvantageMs(double rttPeeker, double rttHolder, double tickHz, int interpTicks) {
        double tick = 1000 / tickHz;
        return rttPeeker / 2 + tick / 2 + tick / 2 + rttHolder / 2 + interpTicks * tick;
    }
}
