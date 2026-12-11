package systemdesign.casestudies.payments;

/**
 * Dinheiro como número inteiro de centavos ({@code long}), nunca como {@code double}.
 *
 * {@code double} guarda frações binárias: 0,1 não existe exatamente em binário, e somar 0,1 dez vezes
 * não dá 1,0. Em pagamentos, um centavo de diferença quebra a conciliação. Com centavos inteiros,
 * soma e subtração são exatas; só a divisão (taxas, rateios) precisa de uma regra explícita de arredondamento.
 */
public final class Money {

    private Money() {
    }

    /** R$ 1.234,56 a partir de 123456 centavos. */
    public static String fmt(long cents) {
        String sign = cents < 0 ? "−" : "";
        long abs = Math.abs(cents);
        return String.format("%sR$ %,d,%02d", sign, abs / 100, abs % 100);
    }

    /** Taxa percentual em pontos-base (290 = 2,90%), arredondada para o centavo mais próximo (meio para cima). */
    public static long percent(long cents, long basisPoints) {
        return Math.floorDiv(cents * basisPoints + 5_000, 10_000);
    }

    /**
     * Divide {@code total} em {@code parts} partes que somam EXATAMENTE o total (maiores restos):
     * 100,00 em 3 vira 33,34 + 33,33 + 33,33, e não 33,33 × 3 = 99,99.
     */
    public static long[] split(long total, int parts) {
        long[] out = new long[parts];
        long base = total / parts, rest = total % parts;
        for (int i = 0; i < parts; i++) out[i] = base + (i < rest ? 1 : 0);
        return out;
    }
}
