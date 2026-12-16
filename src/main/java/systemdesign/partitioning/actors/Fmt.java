package systemdesign.partitioning.actors;

import java.util.Locale;

/** Formatação em pt-BR (vírgula decimal). */
final class Fmt {
    private Fmt() {
    }

    static final Locale BR = Locale.forLanguageTag("pt-BR");

    /** µs → "12,345 ms". */
    static String ms(long us) {
        return String.format(BR, "%,.3f ms", us / 1000.0);
    }

    static String f(String fmt, Object... a) {
        return String.format(BR, fmt, a);
    }
}
