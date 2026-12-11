package systemdesign.casestudies.urlshortener;

/**
 * Base62: 0-9, a-z, A-Z. Só caracteres seguros em URL, sem precisar de escape.
 *
 * Cada caractere carrega log₂62 ≈ 5,95 bits. Com 7 caracteres: 62⁷ ≈ 3,5 trilhões de códigos.
 */
public final class Base62 {

    static final String ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private Base62() {
    }

    /** Codifica um número >= 0 (tratado como sem sinal). */
    public static String encode(long n) {
        if (n == 0) return "0";
        StringBuilder sb = new StringBuilder();
        while (n != 0) {
            int d = (int) Long.remainderUnsigned(n, 62);
            sb.append(ALPHABET.charAt(d));
            n = Long.divideUnsigned(n, 62);
        }
        return sb.reverse().toString();
    }

    /** Codifica com tamanho fixo, completando com '0' à esquerda. */
    public static String encode(long n, int width) {
        String s = encode(n);
        return s.length() >= width ? s : "0".repeat(width - s.length()) + s;
    }

    public static long decode(String s) {
        long n = 0;
        for (char c : s.toCharArray()) n = n * 62 + ALPHABET.indexOf(c);
        return n;
    }

    public static long space(int length) {
        long s = 1;
        for (int i = 0; i < length; i++) s *= 62;
        return s;
    }
}
