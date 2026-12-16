package systemdesign.messaging.durableexecution;

import java.util.Locale;

/** Formatação de instantes e durações do relógio simulado. */
final class Fmt {

    private Fmt() {
    }

    static final long S = 1_000, MIN = 60 * S, H = 60 * MIN, D = 24 * H;

    /** Instante: "T+0,200 s", "T+20 min 0,300 s", "T+5 h 0,100 s", "T+30 d 0,650 s". */
    static String t(long ms) {
        StringBuilder sb = new StringBuilder("T+");
        long d = ms / D, h = ms % D / H, m = ms % H / MIN, rest = ms % MIN;
        if (d > 0) sb.append(d).append(" d ");
        if (h > 0) sb.append(h).append(" h ");
        if (m > 0) sb.append(m).append(" min ");
        if (rest > 0 || sb.length() == 2) sb.append(secs(rest));
        return sb.toString().trim();
    }

    /** Duração curta: "1 s", "1,5 s", "30 min", "48 h", "30 d". */
    static String d(long ms) {
        if (ms % D == 0 && ms >= D) return ms / D + " d";
        if (ms % H == 0 && ms >= H) return ms / H + " h";
        if (ms % MIN == 0 && ms >= MIN) return ms / MIN + " min";
        if (ms % S == 0) return ms / S + " s";
        return String.format(Locale.forLanguageTag("pt-BR"), "%.1f s", ms / 1000.0);
    }

    private static String secs(long ms) {
        return String.format(Locale.forLanguageTag("pt-BR"), "%.3f s", ms / 1000.0);
    }
}
