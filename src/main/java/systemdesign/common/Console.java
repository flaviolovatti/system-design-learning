package systemdesign.common;

/**
 * Helpers de saída compartilhados pelas demos, para que todas imprimam no mesmo formato.
 */
public final class Console {

    private Console() {
    }

    /** Imprime um título de cenário emoldurado por '='. */
    public static void title(String t) {
        System.out.println();
        System.out.println("=".repeat(t.length()));
        System.out.println(t);
        System.out.println("=".repeat(t.length()));
    }
}
