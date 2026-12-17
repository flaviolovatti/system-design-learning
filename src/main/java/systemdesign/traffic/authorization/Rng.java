package systemdesign.traffic.authorization;

/**
 * Gerador mulberry32 com semente fixa. É o mesmo gerador do JavaScript da página
 * docs/traffic/94-authorization-zanzibar.html: a multiplicação de int do Java faz o papel do Math.imul.
 */
final class Rng {
    private int a;

    Rng(int seed) {
        a = seed;
    }

    double next() {
        a += 0x6D2B79F5;
        int t = a;
        t = (t ^ (t >>> 15)) * (t | 1);
        t ^= t + (t ^ (t >>> 7)) * (t | 61);
        return ((t ^ (t >>> 14)) & 0xFFFFFFFFL) / 4294967296.0;
    }

    int nextInt(int n) {
        return (int) (next() * n);
    }

    boolean chance(double p) {
        return next() < p;
    }

    double gauss() {
        double u1 = 1 - next(), u2 = next();
        return Math.sqrt(-2 * Math.log(u1)) * Math.cos(2 * Math.PI * u2);
    }

    double exp(double mean) {
        return -Math.log(1 - next()) * mean;
    }
}
