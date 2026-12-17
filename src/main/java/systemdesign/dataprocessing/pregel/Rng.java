package systemdesign.dataprocessing.pregel;

/** SplitMix64 com semente fixa: o grafo sintético sai igual em toda execução. */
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

    /** Mistura de 32 bits (estilo murmur3 fmix) para hash de id de vértice e de aresta. */
    static int mix(int x) {
        x ^= x >>> 16;
        x *= 0x85ebca6b;
        x ^= x >>> 13;
        x *= 0xc2b2ae35;
        x ^= x >>> 16;
        return x;
    }
}
