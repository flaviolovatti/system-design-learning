package systemdesign.resilience.progressivedelivery;

/**
 * Os testes estatísticos que um analisador de canary usa (como o Kayenta, do Spinnaker).
 *
 * Duas proporções: "a taxa de erro da versão nova é maior que a da antiga, além do acaso?"
 * z = (p1 − p0) / √(p·(1−p)·(1/n1 + 1/n0)), com p = taxa combinada.
 *
 * Uma proporção contra um valor fixo: "a taxa de agora é maior que a de ontem?"
 * z = (p − p0) / √(p0·(1−p0)/n). É o que sobra quando não há uma linha de base rodando junto.
 */
final class Stats {

    /** z para um lado (p &lt; 0,001): só acusa piora. */
    static final double Z_999 = 3.09;
    static final double Z_95 = 1.645;

    private Stats() {
    }

    static double twoProportionZ(long e1, long n1, long e0, long n0) {
        if (n1 == 0 || n0 == 0) return 0;
        double p1 = (double) e1 / n1, p0 = (double) e0 / n0;
        double p = (double) (e1 + e0) / (n1 + n0);
        double se = Math.sqrt(p * (1 - p) * (1.0 / n1 + 1.0 / n0));
        return se == 0 ? 0 : (p1 - p0) / se;
    }

    static double oneProportionZ(long e, long n, double p0) {
        if (n == 0) return 0;
        double p = (double) e / n;
        return (p - p0) / Math.sqrt(p0 * (1 - p0) / n);
    }

    /**
     * Requisições na versão nova para detectar a piora p0 → p1 com significância de um lado (zAlpha)
     * e poder de 80% (zBeta = 0,84), com linha de base muito maior que o canary.
     */
    static double sampleSize(double p0, double p1, double zAlpha) {
        double zBeta = 0.84;
        double delta = p1 - p0;
        return Math.pow(zAlpha * Math.sqrt(p0 * (1 - p0)) + zBeta * Math.sqrt(p1 * (1 - p1)), 2) / (delta * delta);
    }
}
