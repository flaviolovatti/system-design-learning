package systemdesign.resilience.chaos;

/**
 * Um experimento de caos sobre a página de produto de uma loja, requisição a requisição, segundo a segundo.
 *
 * <p>Premissas declaradas (as mesmas do simulador da página):
 * <ul>
 *   <li>1.000 req/s chegam ao frontend; cada uma ocupa uma thread de um pool compartilhado de 600 (3 instâncias × 200).</li>
 *   <li>Requisição normal: 50 ms de handler + 30 ms da chamada à recomendação = 80 ms de thread ocupada.</li>
 *   <li>O cliente desiste em 1.000 ms (deadline); a thread fica presa até a chamada interna voltar ou estourar o timeout.</li>
 *   <li>Erro de fundo de 0,2% em qualquer requisição.</li>
 *   <li>Pool: pela Lei de Little, threads em uso = taxa × tempo de ocupação; acima de 600, a fração 600/demanda é aceita
 *       e o resto recebe 503 — vale para os dois grupos, controle e experimento.</li>
 *   <li>A recomendação é "não crítica": se falhar e o fallback funcionar, a página sai sem ela (sucesso degradado).</li>
 * </ul>
 * Cada requisição consome exatamente três sorteios (grupo, admissão, erro), então duas execuções com a mesma semente,
 * com ou sem falha, veem os mesmos números aleatórios: a diferença de erros entre elas é causada só pelo experimento.
 */
final class Experiment {

    static final int RATE = 1000, T = 300, START = 30, POOL = 600;
    static final int HANDLER = 50, REC_NORMAL = 30, DEADLINE = 1000, ROLLBACK = 3;
    static final double BASE_ERR = 0.002, SLO = 0.99;
    static final int ABS_WINDOW = 10;

    enum Fault {
        LAT300("+300 ms na recomendação"), LAT2000("+2 s na recomendação"),
        DOWN("recomendação fora (erro imediato)"), ERR("erro extra no grupo experimento");
        final String label;
        Fault(String l) { label = l; }
    }

    enum Guard {
        NONE("nenhuma"), REL("relativa (experimento × controle)"), REL_ABS("relativa + SLO absoluto");
        final String label;
        Guard(String l) { label = l; }
    }

    static final double[] PROGRESSIVE = {0.01, 0.05, 0.25, 1.0};
    static final double[] DIRECT = {1.0, 1.0, 1.0, 1.0};

    // ---- configuração ----
    Fault fault = Fault.LAT2000;
    double extraErr = 0;
    int timeoutMs = 0; // 0 = sem timeout
    boolean fallbackOk = true;
    double[] stages = PROGRESSIVE;
    int stageSec = 60;
    Guard guard = Guard.REL_ABS;
    int window = 30, minN = 200;
    double delta = 0.01;
    int seed = 42;
    boolean faultOn = true;

    // ---- resultado ----
    final int[] expN = new int[T], expErr = new int[T], ctlN = new int[T], ctlErr = new int[T];
    final int[] degraded = new int[T], rejected = new int[T];
    final double[] fraction = new double[T], demandSeries = new double[T];
    int abortAt = -1;
    String abortReason = "";
    double maxFraction = 0;

    /** Latência da recomendação sob falha (ms); -1 = erro imediato. */
    int faultLatency() {
        return switch (fault) {
            case LAT300 -> 300;
            case LAT2000 -> 2000;
            case DOWN -> -1;
            case ERR -> REC_NORMAL;
        };
    }

    /** Tempo de thread ocupada (ms) de uma requisição do grupo experimento com a falha ativa. */
    int holdExp() {
        int lat = faultLatency();
        if (lat < 0) return HANDLER + 5;
        if (timeoutMs == 0 || lat <= timeoutMs) return HANDLER + lat;
        return HANDLER + timeoutMs;
    }

    /** 0 = sucesso, 1 = sucesso degradado (fallback), 2 = erro — antes do erro de fundo. */
    int outcomeExp() {
        int lat = faultLatency();
        if (fault == Fault.ERR) return 0;
        boolean recFailed;
        int done;
        if (lat < 0) { recFailed = true; done = HANDLER + 5; }
        else if (timeoutMs == 0 || lat <= timeoutMs) { recFailed = false; done = HANDLER + lat; }
        else { recFailed = true; done = HANDLER + timeoutMs; }
        if (done > DEADLINE) return 2;
        if (!recFailed) return 0;
        return fallbackOk ? 1 : 2;
    }

    double stageFraction(int t) {
        if (t < START) return 0;
        int k = (t - START) / stageSec;
        return k < stages.length ? stages[k] : 0;
    }

    Experiment run() {
        Rng rng = new Rng(seed);
        int hold = holdExp(), out = outcomeExp();
        for (int t = 0; t < T; t++) {
            double f = stageFraction(t);
            if (abortAt >= 0 && t >= abortAt + ROLLBACK) f = 0;
            fraction[t] = f;
            if (f > maxFraction) maxFraction = f;
            boolean active = faultOn && f > 0;
            double holdE = active ? hold : HANDLER + REC_NORMAL;
            double demand = RATE * (f * holdE + (1 - f) * (HANDLER + REC_NORMAL)) / 1000.0;
            demandSeries[t] = demand;
            double r = Math.min(1.0, POOL / demand);
            for (int i = 0; i < RATE; i++) {
                double u1 = rng.next(), u2 = rng.next(), u3 = rng.next();
                boolean exp = u1 < f;
                boolean err;
                boolean deg = false;
                if (u2 >= r) { err = true; rejected[t]++; }
                else if (exp && active) {
                    int o = out;
                    double base = BASE_ERR + (fault == Fault.ERR ? extraErr : 0);
                    if (o == 2) err = true;
                    else { err = u3 < base; deg = !err && o == 1; }
                } else err = u3 < BASE_ERR;
                if (exp) { expN[t]++; if (err) expErr[t]++; }
                else { ctlN[t]++; if (err) ctlErr[t]++; }
                if (deg) degraded[t]++;
            }
            if (guard != Guard.NONE && abortAt < 0 && stageFraction(t) > 0) check(t);
        }
        return this;
    }

    private void check(int t) {
        int a = Math.max(START, t - window + 1);
        long eN = 0, eE = 0, cN = 0, cE = 0;
        for (int s = a; s <= t; s++) { eN += expN[s]; eE += expErr[s]; cN += ctlN[s]; cE += ctlErr[s]; }
        if (eN >= minN && cN > 0 && (double) eE / eN - (double) cE / cN > delta) {
            abortAt = t + 1; abortReason = "relativa"; return;
        }
        if (guard == Guard.REL_ABS) {
            int b = Math.max(START, t - ABS_WINDOW + 1);
            long n = 0, e = 0;
            for (int s = b; s <= t; s++) { n += expN[s] + ctlN[s]; e += expErr[s] + ctlErr[s]; }
            if (n > 0 && (double) (n - e) / n < SLO) { abortAt = t + 1; abortReason = "SLO"; }
        }
    }

    long totalErr() { long s = 0; for (int t = 0; t < T; t++) s += expErr[t] + ctlErr[t]; return s; }
    long totalExpErr() { long s = 0; for (int x : expErr) s += x; return s; }
    long totalCtlErr() { long s = 0; for (int x : ctlErr) s += x; return s; }
    long totalExpN() { long s = 0; for (int x : expN) s += x; return s; }
    long totalCtlN() { long s = 0; for (int x : ctlN) s += x; return s; }
    long totalDegraded() { long s = 0; for (int x : degraded) s += x; return s; }
    long totalRejected() { long s = 0; for (int x : rejected) s += x; return s; }

    /** Mesma configuração e semente, sem a falha: o "dia normal" usado para medir os erros a mais. */
    Experiment baseline() {
        Experiment b = copy();
        b.faultOn = false;
        return b.run();
    }

    Experiment copy() {
        Experiment e = new Experiment();
        e.fault = fault; e.extraErr = extraErr; e.timeoutMs = timeoutMs; e.fallbackOk = fallbackOk;
        e.stages = stages; e.stageSec = stageSec; e.guard = guard; e.window = window; e.minN = minN;
        e.delta = delta; e.seed = seed; e.faultOn = faultOn;
        return e;
    }
}
