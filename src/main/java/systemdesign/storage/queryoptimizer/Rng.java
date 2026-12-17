package systemdesign.storage.queryoptimizer;

/** SplitMix64 com semente fixa: os dados sintéticos e as amostras saem iguais em toda execução. */
final class Rng {
    private long s;

    Rng(long seed) {
        s = seed;
    }

    long next() {
        s += 0x9e3779b97f4a7c15L;
        long z = s;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    int below(int n) {
        return (int) Long.remainderUnsigned(next(), n);
    }

    double unit() {
        return (next() >>> 11) * 0x1.0p-53;
    }

    /** Normal padrão por Box-Muller, com StrictMath para dar o mesmo resultado em qualquer JVM. */
    double gauss() {
        double u1 = Math.max(unit(), 1e-300);
        double u2 = unit();
        return StrictMath.sqrt(-2 * StrictMath.log(u1)) * StrictMath.cos(2 * StrictMath.PI * u2);
    }
}
