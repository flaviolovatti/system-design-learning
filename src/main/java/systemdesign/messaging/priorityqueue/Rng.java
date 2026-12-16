package systemdesign.messaging.priorityqueue;

/**
 * Gerador pseudoaleatório mulberry32: 32 bits, sem estado escondido, igual bit a bit ao da página
 * (docs/messaging/83-priority-queues.html usa a mesma função em JavaScript com Math.imul).
 */
public final class Rng {

    private int a;

    public Rng(int seed) {
        this.a = seed;
    }

    /** Próximo valor sem sinal, de 0 a 2^32 - 1. */
    public long next() {
        a += 0x6D2B79F5;
        int t = a;
        t = (t ^ (t >>> 15)) * (t | 1);
        t ^= t + (t ^ (t >>> 7)) * (t | 61);
        return Integer.toUnsignedLong(t ^ (t >>> 14));
    }

    /** true com probabilidade perHundredK / 100.000. */
    public boolean chance(int perHundredK) {
        return next() % 100_000 < perHundredK;
    }
}
