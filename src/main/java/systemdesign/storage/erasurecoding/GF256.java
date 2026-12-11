package systemdesign.storage.erasurecoding;

/**
 * Aritmética no corpo finito GF(2^8): os 256 valores de um byte, com soma e multiplicação que
 * nunca saem do byte e em que todo valor diferente de zero tem inverso.
 *
 *  - Soma (e subtração) é XOR: a + a = 0, por isso "desfazer" uma soma é somar de novo.
 *  - Multiplicação é a de polinômios com coeficientes em {0,1}, reduzida pelo polinômio
 *    x^8 + x^4 + x^3 + x^2 + 1 (0x11D), o mesmo de muitas implementações de Reed-Solomon.
 *    Com 2 como gerador, todo valor ≠ 0 é 2^i para algum i, então a·b = 2^(log a + log b).
 *
 * Isso permite fazer álgebra linear (matrizes, inversa, Gauss) sobre bytes, sem arredondamento.
 */
final class GF256 {

    static final int POLY = 0x11D;
    static final int[] EXP = new int[512];
    static final int[] LOG = new int[256];
    /** Tabela de multiplicação completa (64 KB): deixa o laço de codificação rápido. */
    static final byte[][] MUL = new byte[256][256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= POLY;
        }
        for (int i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
        for (int a = 0; a < 256; a++) {
            for (int b = 0; b < 256; b++) MUL[a][b] = (byte) mul(a, b);
        }
    }

    private GF256() {
    }

    static int add(int a, int b) {
        return a ^ b;
    }

    static int mul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    static int div(int a, int b) {
        if (b == 0) throw new ArithmeticException("divisão por zero em GF(256)");
        if (a == 0) return 0;
        return EXP[LOG[a] + 255 - LOG[b]];
    }

    static int inv(int a) {
        return div(1, a);
    }
}
