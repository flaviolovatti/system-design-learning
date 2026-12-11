package systemdesign.resilience.progressivedelivery;

import java.util.BitSet;
import java.util.Random;

/**
 * Simulação de um deploy, segundo a segundo, numa frota que recebe 1.000 requisições/s de 200 mil usuários.
 *
 * Cada requisição cai na versão antiga ou na nova conforme a estratégia; a nova pode ter um bug (erro a mais,
 * talvez só num segmento de usuários). Um monitor confere a cada minuto se a versão nova piorou e, se piorou,
 * dispara o rollback, que leva um tempo diferente em cada estratégia.
 *
 * Raio de impacto = quem viu um erro causado pelo bug, até o rollback terminar.
 */
final class Rollout {

    enum Strategy {
        BIG_BANG("big-bang (troca tudo)"),
        ROLLING("rolling (1 de 20 a cada 30 s)"),
        BLUE_GREEN("blue-green (vira 100% de uma vez)"),
        CANARY("canary 1% → 5% → 25% → 100%");

        final String label;

        Strategy(String label) {
            this.label = label;
        }
    }

    enum Detection {
        /** Compara a versão nova com a antiga rodando AO MESMO TEMPO (linha de base). */
        CONCURRENT,
        /** Igual, mas também por segmento (plataforma), com Bonferroni para 3 testes. */
        CONCURRENT_SEGMENTED,
        /** Compara a versão nova com a taxa de ontem (não há linha de base rodando). */
        HISTORICAL,
        NONE
    }

    static final int USERS = 200_000, RPS = 1_000, INSTANCES = 20;
    static final String[] PLATFORMS = {"iOS", "Android", "web"};

    // ---- configuração ----
    Strategy strategy = Strategy.CANARY;
    Detection detection = Detection.CONCURRENT;
    double baseError = 0.005;          // taxa de erro "normal" das duas versões
    double historicalBase = 0.005;     // o que o monitor acha que é normal (ontem)
    double bugExtra = 0.025;           // erro a mais na versão nova
    int bugPlatform = -1;              // -1 = todos; senão só essa plataforma
    double[] canarySteps = {0.01, 0.05, 0.25, 1.0};
    int bakeSec = 600;                 // tempo em cada etapa do canary
    int checkEverySec = 60;
    int durationSec = 3_600;
    boolean assignByUser = true;       // canary por hash estável do usuário × sorteio por requisição
    int incidentFrom = -1, incidentTo = -1;
    double incidentExtra = 0;          // dependência ruim: piora as DUAS versões nesse intervalo
    long seed = 1;

    // ---- resultado ----
    int detectedAt = -1, rollbackDoneAt = -1, promotedAt = -1;
    long bugErrors, newRequests, totalErrors;
    int affectedUsers, exposedUsers, flickerUsers;
    String reason = "";

    Rollout run() {
        Random rnd = new Random(seed);
        BitSet affected = new BitSet(USERS), sawNew = new BitSet(USERS), sawOld = new BitSet(USERS);
        long[] cN = new long[4], cE = new long[4], bN = new long[4], bE = new long[4];   // [0] total, [1..3] por plataforma
        long[] winN = new long[durationSec + 1], winE = new long[durationSec + 1];        // nova versão, por segundo
        int rollbackStart = -1, rollbackDur = 0;
        int stage = 0, stageStart = 0;
        boolean fullyPromoted = false;

        for (int t = 0; t < durationSec; t++) {
            double share = shareAt(t, stage, rollbackStart);
            if (rollbackDoneAt >= 0) share = 0;
            double base = baseError + (t >= incidentFrom && t < incidentTo ? incidentExtra : 0);
            for (int r = 0; r < RPS; r++) {
                int user = rnd.nextInt(USERS);
                int platform = platformOf(user);
                boolean onNew = assignByUser ? bucket(user) < share * 10_000 : rnd.nextDouble() < share;
                double u = rnd.nextDouble();
                boolean err;
                if (onNew) {
                    newRequests++;
                    sawNew.set(user);
                    double extra = (bugPlatform < 0 || bugPlatform == platform) ? bugExtra : 0;
                    err = u < base + extra;
                    if (u >= base && err) {
                        bugErrors++;
                        affected.set(user);
                    }
                    cN[0]++; cN[platform + 1]++;
                    if (err) { cE[0]++; cE[platform + 1]++; }
                    winN[t]++;
                    if (err) winE[t]++;
                } else {
                    sawOld.set(user);
                    err = u < base;
                    bN[0]++; bN[platform + 1]++;
                    if (err) { bE[0]++; bE[platform + 1]++; }
                }
                if (err) totalErrors++;
            }

            // promoção das etapas do canary
            if (strategy == Strategy.CANARY && detectedAt < 0 && t - stageStart >= bakeSec && stage < canarySteps.length - 1) {
                stage++;
                stageStart = t;
                cN = new long[4]; cE = new long[4]; bN = new long[4]; bE = new long[4];   // cada etapa é analisada à parte
                if (stage == canarySteps.length - 1) promotedAt = t;
            }
            if ((strategy == Strategy.CANARY && stage == canarySteps.length - 1) || strategy == Strategy.BIG_BANG || strategy == Strategy.BLUE_GREEN
                    || (strategy == Strategy.ROLLING && t >= 30 * (INSTANCES - 1))) fullyPromoted = true;

            // monitor
            if (detectedAt < 0 && detection != Detection.NONE && t > 0 && t % checkEverySec == 0 && share > 0) {
                boolean alarm;
                boolean concurrentPossible = share < 1.0 && bN[0] > 0;
                if (detection == Detection.HISTORICAL || !concurrentPossible) {
                    long n = 0, e = 0;
                    for (int s = Math.max(0, t - 300); s < t; s++) { n += winN[s]; e += winE[s]; }
                    alarm = n > 0 && Stats.oneProportionZ(e, n, historicalBase) > Stats.Z_999;
                    if (alarm) reason = "taxa da versão nova acima da de ontem";
                } else {
                    alarm = Stats.twoProportionZ(cE[0], cN[0], bE[0], bN[0]) > Stats.Z_999;
                    if (alarm) reason = "versão nova pior que a antiga (total)";
                    if (!alarm && detection == Detection.CONCURRENT_SEGMENTED) {
                        double zBonf = 3.40;   // p < 0,001 / 3 testes
                        for (int p = 1; p <= 3 && !alarm; p++) {
                            if (Stats.twoProportionZ(cE[p], cN[p], bE[p], bN[p]) > zBonf) {
                                alarm = true;
                                reason = "versão nova pior em " + PLATFORMS[p - 1];
                            }
                        }
                    }
                }
                if (alarm) {
                    detectedAt = t;
                    rollbackStart = t;
                    rollbackDur = rollbackSec(share);
                }
            }
            if (rollbackStart >= 0 && rollbackDoneAt < 0 && t >= rollbackStart + rollbackDur) rollbackDoneAt = t;
        }
        affectedUsers = affected.cardinality();
        exposedUsers = sawNew.cardinality();
        BitSet both = (BitSet) sawNew.clone();
        both.and(sawOld);
        flickerUsers = both.cardinality();
        if (!fullyPromoted && detectedAt < 0) reason = "não terminou a promoção";
        return this;
    }

    /** Fatia do tráfego na versão nova no segundo t. */
    private double shareAt(int t, int stage, int rollbackStart) {
        switch (strategy) {
            case BIG_BANG, BLUE_GREEN:
                return 1.0;
            case ROLLING: {
                int newInstances = Math.min(INSTANCES, 1 + t / 30);
                if (rollbackStart >= 0) {
                    int atStart = Math.min(INSTANCES, 1 + rollbackStart / 30);
                    newInstances = Math.max(0, atStart - (t - rollbackStart) / 15);   // desfaz 1 a cada 15 s
                }
                return (double) newInstances / INSTANCES;
            }
            default:
                return canarySteps[stage];
        }
    }

    /** Quanto o rollback demora depois do alarme. */
    private int rollbackSec(double shareNow) {
        return switch (strategy) {
            case BIG_BANG -> 300;                    // novo deploy da versão antiga em toda a frota
            case BLUE_GREEN, CANARY -> 10;           // só muda o roteamento: a versão antiga ainda está de pé
            case ROLLING -> (int) Math.ceil(shareNow * INSTANCES) * 15 + 1;
        };
    }

    static int platformOf(int user) {
        int h = bucket(user * 31 + 7);
        return h < 500 ? 0 : h < 5_000 ? 1 : 2;      // iOS 5%, Android 45%, web 50%
    }

    /** Hash estável do usuário em [0, 10.000): o mesmo usuário cai sempre no mesmo grupo. */
    static int bucket(int user) {
        long h = user * 0x9E3779B97F4A7C15L;
        h ^= h >>> 32;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 29;
        return (int) Math.floorMod(h, 10_000L);
    }
}
