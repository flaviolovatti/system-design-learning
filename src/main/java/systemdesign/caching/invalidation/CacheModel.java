package systemdesign.caching.invalidation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Um banco (fonte da verdade), um cache cache-aside na frente e muitos clientes concorrentes.
 *
 * <p>Cada chave do banco tem uma versão inteira que sobe a cada escrita; o cache guarda a versão que leu.
 * As estratégias mudam três coisas: o que a escrita faz no cache ({@link WriteMode}), o que protege o
 * {@code set} de quem leu o banco antes da escrita ({@link Guard}) e quem dispara a invalidação (a
 * aplicação ou o CDC lendo o log do banco).
 *
 * <p>"Leitura velha" aqui é uma leitura que devolveu uma versão que já tinha sido substituída no banco
 * há mais de {@link #STALE_MS} ms: o atraso normal de uma leitura concorrente com a escrita não conta.
 */
final class CacheModel {

    static final double STALE_MS = 100;

    enum WriteMode { DELETE_AFTER, DELETE_BEFORE, UPDATE_CACHE, DOUBLE_DELETE }

    enum Guard { NONE, VERSION, LEASE }

    record Config(String name, WriteMode mode, Guard guard, boolean cdc) {
    }

    static final class Params {
        int keys = 200;
        double readsPerSec = 2000;
        double writesPerSec = 50;
        double ttlMs = 60_000;
        double dbReadMeanMs = 2;
        double dbWriteMeanMs = 3;
        /** Probabilidade de um processo pausar (GC, réplica lenta, rede) entre ler/gravar e mexer no cache. */
        double slowProb = 0.01;
        double slowMs = 150;
        /** Probabilidade de o processo cair entre o commit no banco e o delete no cache. */
        double crashProb = 0;
        double cdcLagMeanMs = 100;
        double doubleDeleteMs = 500;
        double leaseMs = 2000;
        double leaseRetryMs = 10;
        int leaseRetries = 50;
        /** Fração dos acessos (leituras e escritas) concentrada na chave 0. */
        double hotShare = 0;
        /** Se maior que zero, o delete vai por uma fila assíncrona e a escrita confirma no commit. */
        double asyncDeleteMeanMs = 0;
        /** Se maior que zero, o miss lê de uma réplica que está esse tanto atrás do primário. */
        double replicaLagMs = 0;
        double durationMs = 120_000;
        double zipf = 1.0;
        /** Escritas seguem o mesmo Zipf das leituras; se falso, são uniformes entre as chaves. */
        boolean zipfWrites = true;
        long seed = 77;
    }

    static final class Result {
        long reads, hits, dbReads, staleReads, setsRefused, leaseWaits, lostInvalidations, writes;
        long episodes, longEpisodes;
        double maxStaleAgeRead, maxEpisodeMs, staleKeyTimeMs;
        long hotDbReads, hotInvalidations;

        double hitRate() {
            return (double) hits / reads;
        }
    }

    final Sim sim;
    final Params p;
    final Config cfg;
    final Result res = new Result();
    private final int[] db;
    private final List<List<Double>> commits = new ArrayList<>();
    private final int[] cVer;
    private final boolean[] cTomb;
    private final double[] cExp;
    private final long[] leaseTok;
    private final double[] leaseExp;
    private final double[] staleSince;
    private long tokSeq;
    private final double[] cdf;
    /** Linha do tempo legível, usada só no cenário roteirizado. */
    final List<String> log = new ArrayList<>();
    boolean logging;

    CacheModel(Config cfg, Params p) {
        this.cfg = cfg;
        this.p = p;
        this.sim = new Sim(p.seed);
        int n = p.keys;
        db = new int[n];
        cVer = new int[n];
        cTomb = new boolean[n];
        cExp = new double[n];
        leaseTok = new long[n];
        leaseExp = new double[n];
        staleSince = new double[n];
        java.util.Arrays.fill(cVer, -1);
        java.util.Arrays.fill(staleSince, -1);
        for (int i = 0; i < n; i++) {
            List<Double> c = new ArrayList<>();
            c.add(0.0);
            commits.add(c);
        }
        cdf = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += 1 / Math.pow(i + 1, p.zipf);
            cdf[i] = sum;
        }
        for (int i = 0; i < n; i++) cdf[i] /= sum;
    }

    // ---------- carga aleatória ----------

    Result run() {
        sim.after(sim.exp(1000 / p.readsPerSec), this::nextRead);
        sim.after(sim.exp(1000 / p.writesPerSec), this::nextWrite);
        sim.after(10, this::sample);
        sim.run(p.durationMs);
        for (int k = 0; k < p.keys; k++) if (staleSince[k] >= 0) closeEpisode(k);
        return res;
    }

    private void nextRead() {
        read(pickKey(), null);
        if (sim.now < p.durationMs) sim.after(sim.exp(1000 / p.readsPerSec), this::nextRead);
    }

    private void nextWrite() {
        write(p.zipfWrites ? pickKey() : sim.rnd.nextInt(p.keys), null);
        if (sim.now < p.durationMs) sim.after(sim.exp(1000 / p.writesPerSec), this::nextWrite);
    }

    int pickKey() {
        if (p.hotShare > 0 && sim.rnd.nextDouble() < p.hotShare) return 0;
        double u = sim.rnd.nextDouble();
        int lo = 0, hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private double cacheMs() {
        return 0.2 + sim.exp(0.1);
    }

    private double net() {
        return 0.3 + sim.exp(0.3);
    }

    private double pause() {
        return sim.rnd.nextDouble() < p.slowProb ? p.slowMs : 0;
    }

    private double dbReadMs() {
        return 0.5 + sim.exp(p.dbReadMeanMs);
    }

    private double dbWriteMs() {
        return 0.5 + sim.exp(p.dbWriteMeanMs);
    }

    // ---------- leitura (cache-aside) ----------

    boolean visible(int k) {
        return cVer[k] >= 0 && !cTomb[k] && cExp[k] > sim.now;
    }

    void read(int k, IntConsumer done) {
        sim.after(cacheMs(), () -> {
            if (visible(k)) {
                res.hits++;
                finish(k, cVer[k], done);
            } else {
                miss(k, 0, done);
            }
        });
    }

    private void miss(int k, int attempt, IntConsumer done) {
        long tok = 0;
        if (cfg.guard() == Guard.LEASE) {
            if (leaseTok[k] != 0 && leaseExp[k] > sim.now && attempt < p.leaseRetries) {
                // Outro cliente já está buscando no banco: espera um pouco e tenta o cache de novo.
                res.leaseWaits++;
                sim.after(p.leaseRetryMs, () -> {
                    if (visible(k)) {
                        res.hits++;
                        finish(k, cVer[k], done);
                    } else {
                        miss(k, attempt + 1, done);
                    }
                });
                return;
            }
            if (leaseTok[k] == 0 || leaseExp[k] <= sim.now) {
                tok = ++tokSeq;
                leaseTok[k] = tok;
                leaseExp[k] = sim.now + p.leaseMs;
            }
        }
        long token = tok;
        sim.after(dbReadMs(), () -> {
            int v = p.replicaLagMs > 0 ? versionAt(k, sim.now - p.replicaLagMs) : db[k];
            res.dbReads++;
            if (k == 0) res.hotDbReads++;
            finish(k, v, done);
            sim.after(net() + pause(), () -> trySet(k, v, token));
        });
    }

    private void finish(int k, int v, IntConsumer done) {
        res.reads++;
        if (v < db[k]) {
            double age = sim.now - commitTime(k, v + 1);
            if (age > STALE_MS) {
                res.staleReads++;
                res.maxStaleAgeRead = Math.max(res.maxStaleAgeRead, age);
            }
        }
        if (done != null) done.accept(v);
    }

    /** O {@code set} depois de um miss: é aqui que um leitor atrasado pode sobrescrever o delete. */
    boolean trySet(int k, int v, long token) {
        switch (cfg.guard()) {
            case LEASE -> {
                if (token == 0 || leaseTok[k] != token) {
                    res.setsRefused++;
                    note(k, "set v" + v + " RECUSADO: o lease foi invalidado pelo delete");
                    return false;
                }
                leaseTok[k] = 0;
            }
            case VERSION -> {
                boolean present = cVer[k] >= 0 && cExp[k] > sim.now;
                if (present && (cVer[k] > v || (cVer[k] == v && !cTomb[k]))) {
                    if (cVer[k] > v) res.setsRefused++;
                    note(k, "set v" + v + " RECUSADO: o cache já conhece v" + cVer[k] + (cTomb[k] ? " (lápide)" : ""));
                    return false;
                }
            }
            default -> {
            }
        }
        put(k, v);
        note(k, "set v" + v + " gravado no cache (TTL " + (long) (p.ttlMs / 1000) + " s)");
        return true;
    }

    private void put(int k, int v) {
        cVer[k] = v;
        cTomb[k] = false;
        cExp[k] = sim.now + p.ttlMs;
    }

    // ---------- escrita ----------

    void write(int k, IntConsumer ack) {
        res.writes++;
        if (cfg.mode() == WriteMode.DELETE_BEFORE) {
            sim.after(net(), () -> {
                invalidate(k, db[k]);
                sim.after(pause() + dbWriteMs(), () -> {
                    int v = commit(k);
                    if (ack != null) ack.accept(v);
                });
            });
            return;
        }
        sim.after(dbWriteMs(), () -> afterCommit(k, commit(k), ack));
    }

    private void afterCommit(int k, int v, IntConsumer ack) {
        if (cfg.cdc()) {
            // O conector lê o log do banco: a invalidação nunca se perde, mas chega com o atraso do CDC.
            sim.after(sim.exp(p.cdcLagMeanMs), () -> invalidate(k, v));
            if (ack != null) ack.accept(v);
            return;
        }
        if (p.crashProb > 0 && sim.rnd.nextDouble() < p.crashProb) {
            res.lostInvalidations++;
            if (ack != null) ack.accept(v);
            return;
        }
        double d = p.asyncDeleteMeanMs > 0 ? sim.exp(p.asyncDeleteMeanMs) : net() + pause();
        if (p.asyncDeleteMeanMs > 0 && ack != null) ack.accept(v);
        IntConsumer syncAck = p.asyncDeleteMeanMs > 0 ? null : ack;
        switch (cfg.mode()) {
            case UPDATE_CACHE -> sim.after(d, () -> {
                if (cfg.guard() == Guard.VERSION) trySet(k, v, 0);
                else put(k, v);
                if (syncAck != null) syncAck.accept(v);
            });
            case DOUBLE_DELETE -> {
                sim.after(d, () -> {
                    invalidate(k, v);
                    if (syncAck != null) syncAck.accept(v);
                });
                sim.after(d + p.doubleDeleteMs, () -> invalidate(k, v));
            }
            default -> sim.after(d, () -> {
                invalidate(k, v);
                if (syncAck != null) syncAck.accept(v);
            });
        }
    }

    private int commit(int k) {
        db[k]++;
        commits.get(k).add(sim.now);
        note(k, "commit v" + db[k] + " no banco");
        return db[k];
    }

    void invalidate(int k, int v) {
        if (cfg.guard() == Guard.VERSION) {
            cVer[k] = Math.max(cVer[k], v);
            cTomb[k] = true;
            cExp[k] = sim.now + p.ttlMs;
        } else {
            cVer[k] = -1;
            cTomb[k] = false;
        }
        if (cfg.guard() == Guard.LEASE) leaseTok[k] = 0;
        if (k == 0) res.hotInvalidations++;
        note(k, cfg.guard() == Guard.VERSION ? "delete: lápide v" + cVer[k] + " no cache" : "delete no cache");
    }

    double commitTime(int k, int v) {
        return commits.get(k).get(v);
    }

    /** Versão que uma réplica atrasada enxerga: a última commitada até o instante {@code t}. */
    int versionAt(int k, double t) {
        List<Double> c = commits.get(k);
        int lo = 0, hi = c.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (c.get(mid) <= t) lo = mid;
            else hi = mid - 1;
        }
        return lo;
    }

    // ---------- medição da velhice no próprio cache ----------

    private void sample() {
        for (int k = 0; k < p.keys; k++) {
            int vis = visible(k) ? cVer[k] : -1;
            boolean stale = vis >= 0 && vis < db[k] && sim.now - commitTime(k, vis + 1) > STALE_MS;
            if (stale) {
                res.staleKeyTimeMs += 10;
                if (staleSince[k] < 0) staleSince[k] = commitTime(k, vis + 1);
            } else if (staleSince[k] >= 0) {
                closeEpisode(k);
            }
        }
        if (sim.now < p.durationMs) sim.after(10, this::sample);
    }

    private void closeEpisode(int k) {
        double d = sim.now - staleSince[k];
        res.episodes++;
        if (d > 1000) res.longEpisodes++;
        res.maxEpisodeMs = Math.max(res.maxEpisodeMs, d);
        staleSince[k] = -1;
    }

    private void note(int k, String s) {
        if (logging) log.add(String.format("t=%6.0f ms  %s", sim.now, s));
    }

    void say(String s) {
        if (logging) log.add(String.format("t=%6.0f ms  %s", sim.now, s));
    }

    // ---------- operações com atrasos fixos, para a linha do tempo roteirizada ----------

    void scriptedRead(int k, String who, double dbDelay, double setDelay) {
        say(who + ": GET no cache");
        if (visible(k)) {
            say(who + ": HIT, devolve v" + cVer[k] + (cVer[k] < db[k] ? "  <-- VELHO (banco está em v" + db[k] + ")" : ""));
            return;
        }
        long tok = 0;
        if (cfg.guard() == Guard.LEASE) {
            tok = ++tokSeq;
            leaseTok[k] = tok;
            leaseExp[k] = sim.now + p.leaseMs;
            say(who + ": MISS, recebe lease #" + tok);
        } else {
            say(who + ": MISS");
        }
        long token = tok;
        sim.after(dbDelay, () -> {
            int v = db[k];
            say(who + ": lê o banco: v" + v + (setDelay > 10 ? "; pausa de " + (long) setDelay + " ms (GC)" : ""));
            sim.after(setDelay, () -> {
                say(who + ": tenta set v" + v);
                trySet(k, v, token);
            });
        });
    }

    void scriptedWrite(int k, String who, double dbDelay, double delDelay) {
        say(who + ": UPDATE no banco");
        sim.after(dbDelay, () -> {
            int v = commit(k);
            sim.after(delDelay, () -> invalidate(k, v));
        });
    }
}
