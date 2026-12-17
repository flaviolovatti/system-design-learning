package systemdesign.resilience.chaos;

/**
 * Gerador mulberry32: 32 bits, rápido e idêntico ao do simulador da página (mesma semente, mesma sequência).
 * Usado só pelo modelo {@link Experiment}; os outros cenários usam {@link java.util.SplittableRandom} com semente fixa.
 */
final class Rng {
    private int a;

    Rng(int seed) {
        this.a = seed;
    }

    double next() {
        a += 0x6D2B79F5;
        int t = (a ^ (a >>> 15)) * (1 | a);
        t = (t + ((t ^ (t >>> 7)) * (61 | t))) ^ t;
        return ((t ^ (t >>> 14)) & 0xFFFFFFFFL) / 4294967296.0;
    }
}
