package systemdesign.storage.erasurecoding;

import java.util.Arrays;
import java.util.Random;

/**
 * Latência de leitura quando um objeto está espalhado em vários nós.
 *
 * Cada nó responde com latência log-normal (mediana ~5 ms) e, em 1% das vezes, está "lento"
 * (GC, disco ocupado, rede): 50 a 300 ms a mais. Ler um objeto replicado é ler UM nó; ler um objeto
 * com RS(k, m) é esperar k fragmentos, ou seja, a k-ésima resposta mais rápida dentre os pedidos.
 * Quem espera vários nós sofre mais com a cauda; pedir mais fragmentos que o necessário compensa.
 */
final class ReadLatency {

    private final Random rnd;

    ReadLatency(long seed) {
        this.rnd = new Random(seed);
    }

    double node() {
        double base = 5 * Math.exp(0.35 * rnd.nextGaussian());
        if (rnd.nextDouble() < 0.01) base += 50 + 250 * rnd.nextDouble();
        return base;
    }

    /** Pede {@code asked} nós e espera os {@code needed} primeiros. {@code down} nós não respondem. */
    double read(int asked, int needed, int down) {
        double[] t = new double[asked];
        for (int i = 0; i < asked; i++) t[i] = i < down ? Double.POSITIVE_INFINITY : node();
        Arrays.sort(t);
        return t[needed - 1];
    }

    /** Percentis de {@code samples} leituras: {p50, p99, p99.9}. */
    double[] percentiles(int asked, int needed, int down, int samples) {
        double[] s = new double[samples];
        for (int i = 0; i < samples; i++) s[i] = read(asked, needed, down);
        Arrays.sort(s);
        return new double[]{s[samples / 2], s[(int) (samples * 0.99)], s[(int) (samples * 0.999)]};
    }
}
