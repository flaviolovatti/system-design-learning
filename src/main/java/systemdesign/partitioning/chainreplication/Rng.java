package systemdesign.partitioning.chainreplication;

/** SplitMix64: gerador pequeno e determinístico (mesma semente, mesma sequência). */
final class Rng {
    private long s;

    Rng(long seed) {
        s = seed;
    }

    long nextLong() {
        long z = (s += 0x9E3779B97F4A7C15L);
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Uniforme em [0, 1). */
    double nextDouble() {
        return (nextLong() >>> 11) * 0x1.0p-53;
    }

    int nextInt(int n) {
        return (int) ((nextLong() >>> 1) % n);
    }

    /** Exponencial com a média dada (StrictMath para dar o mesmo resultado em qualquer JVM). */
    double exp(double mean) {
        return -mean * StrictMath.log(1.0 - nextDouble());
    }
}
