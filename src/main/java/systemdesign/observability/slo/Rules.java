package systemdesign.observability.slo;

import java.util.ArrayList;
import java.util.List;

/** As regras de alerta comparadas na bancada. Cada uma responde: dispara neste minuto? */
final class Rules {

    private Rules() {
    }

    interface Rule {
        String name();

        boolean fires(Burn b, int m);
    }

    record Static(String name, int window, double maxRate) implements Rule {
        public boolean fires(Burn b, int m) {
            return b.ratio(m, window) > maxRate;
        }
    }

    record SingleBurn(String name, int window, double maxBurn) implements Rule {
        public boolean fires(Burn b, int m) {
            return b.burn(m, window) > maxBurn;
        }
    }

    /** Uma janela longa (prova que gastou budget) e uma curta (prova que ainda está gastando). */
    record Pair(int longW, int shortW, double burn) {
        boolean fires(Burn b, int m) {
            return b.burn(m, longW) > burn && b.burn(m, shortW) > burn;
        }
    }

    record MultiWindow(String name, List<Pair> pairs, double minErrors) implements Rule {
        public boolean fires(Burn b, int m) {
            for (Pair p : pairs)
                if (p.fires(b, m) && b.errorsIn(m, p.longW()) >= minErrors) return true;
            return false;
        }
    }

    static final MultiWindow PAGE = new MultiWindow("burn multi-janela (page)",
            List.of(new Pair(60, 5, 14.4), new Pair(360, 30, 6)), 0);
    static final MultiWindow TICKET = new MultiWindow("burn multi-janela (ticket)",
            List.of(new Pair(3 * 1440, 360, 1)), 0);

    static List<Rule> bench() {
        return List.of(
                new Static("limiar fixo: erro > 1% em 5 min", 5, 0.01),
                new SingleBurn("erro > SLO (0,1%) em 10 min", 10, 1.0),
                new SingleBurn("burn > 14,4 só em 1 h", 60, 14.4),
                PAGE, TICKET);
    }

    /** Um trecho contínuo de minutos em que a regra ficou disparada. */
    record Episode(int from, int to) {
    }

    static List<Episode> episodes(Rule r, Burn b, int n) {
        List<Episode> out = new ArrayList<>();
        int start = -1;
        for (int m = 0; m < n; m++) {
            boolean f = r.fires(b, m);
            if (f && start < 0) start = m;
            if (!f && start >= 0) {
                out.add(new Episode(start, m));
                start = -1;
            }
        }
        if (start >= 0) out.add(new Episode(start, n));
        return out;
    }
}
