package systemdesign.resilience.autoscaling;

/** As políticas de escala comparadas na demo. */
final class Policies {

    private Policies() {
    }

    /** Capacidade fixa: o mesmo número de instâncias o tempo todo. */
    static Fleet.Policy fixed(int n) {
        return new Fleet.Policy() {
            public int desired(Fleet f, int m) { return n; }
            public String name() { return "fixa (" + n + ")"; }
        };
    }

    /**
     * Limiar de CPU com degraus: sobe {@code step} se a CPU passa de {@code up} por {@code upFor} minutos;
     * desce 1 se fica abaixo de {@code down} por {@code downFor} minutos; espera {@code cooldown} entre ações.
     */
    static Fleet.Policy threshold(double up, double down, int upFor, int downFor, int step, int cooldown) {
        return new Fleet.Policy() {
            int above, below, lastAction = -1_000;
            public int desired(Fleet f, int m) {
                above = f.lastCpu > up ? above + 1 : 0;
                below = f.lastCpu < down ? below + 1 : 0;
                if (m - lastAction < cooldown) return f.total();
                if (above >= upFor) { above = 0; lastAction = m; return f.total() + step; }
                if (below >= downFor) { below = 0; lastAction = m; return f.total() - 1; }
                return f.total();
            }
            public String name() { return String.format("limiar CPU %.0f%%/%.0f%%", up * 100, down * 100); }
        };
    }

    /**
     * Target tracking: quantas instâncias deixariam a CPU em {@code target}? Sobe na hora; desce só depois de
     * {@code inCooldown} minutos sem subir. A CPU satura em 100%: na sobrecarga, a conta subestima a demanda.
     */
    static Fleet.Policy targetTracking(double target, int inCooldown) {
        return new Fleet.Policy() {
            int lastUp = -1_000;
            public int desired(Fleet f, int m) {
                int want = (int) Math.ceil(f.total() * f.lastCpu / target);
                if (want > f.total()) { lastUp = m; return want; }
                if (m - lastUp < inCooldown) return f.total();
                return want;
            }
            public String name() { return String.format("target tracking %.0f%%", target * 100); }
        };
    }

    /**
     * Target tracking com "instance warmup": instâncias subindo não entram na conta, e nada novo é pedido
     * enquanto elas não ficam prontas. Não passa do ponto, mas sobe em degraus de um boot cada.
     */
    static Fleet.Policy targetTrackingWarmup(double target, int inCooldown) {
        return new Fleet.Policy() {
            int lastUp = -1_000;
            public int desired(Fleet f, int m) {
                if (f.total() > f.ready) return f.total();
                int want = (int) Math.ceil(f.ready * f.lastCpu / target);
                if (want > f.total()) { lastUp = m; return want; }
                if (m - lastUp < inCooldown) return f.total();
                return want;
            }
            public String name() { return String.format("target tracking %.0f%% + warmup", target * 100); }
        };
    }

    /** Pela demanda que chega (req/s ou fila), que não satura como a CPU. Mesma folga do target tracking. */
    static Fleet.Policy arrivals(double target, int inCooldown) {
        return new Fleet.Policy() {
            int lastUp = -1_000;
            public int desired(Fleet f, int m) {
                int want = (int) Math.ceil(f.lastArrival / (100 * target));
                if (want > f.total()) { lastUp = m; return want; }
                if (m - lastUp < inCooldown) return f.total();
                return want;
            }
            public String name() { return String.format("pela demanda/fila %.0f%%", target * 100); }
        };
    }

    /**
     * Preditivo: usa a demanda do mesmo minuto de ontem, adiantada pelo tempo de boot + aquecimento, e nunca
     * fica abaixo do que a demanda observada pede (um piso reativo para o que a previsão não viu).
     */
    static Fleet.Policy predictive(double target, int inCooldown) {
        Fleet.Policy reactive = arrivals(target, inCooldown);
        return new Fleet.Policy() {
            public int desired(Fleet f, int m) {
                int r = reactive.desired(f, m);
                int ahead = m + f.bootMin + f.warmMin - 1440;
                if (ahead < 0 || ahead >= f.demand.length) return r;
                int forecast = (int) Math.ceil(f.demand[ahead] * 1.05 / (100 * target));
                return Math.max(r, forecast);
            }
            public String name() { return "preditivo + piso reativo"; }
        };
    }
}
