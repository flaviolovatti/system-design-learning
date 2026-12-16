package systemdesign.partitioning.actors;

/**
 * Cenário 5: ativação única quando um silo cai ou fica isolado.
 *
 * <p>5 silos, 1.000 atores-contador, 2.000 incrementos/s por 120 s, cada pedido chega por um gateway
 * aleatório. Queda: o silo 2 morre em 20 s e é declarado morto em 30 s (10 s de detecção, premissa).
 * Partição: o silo 4 perde contato com os outros em 40 s; os outros o declaram morto em 50 s; ele só
 * descobre em 55 s (lê a tabela de membros) e para. Nesse intervalo, o ator que estava no silo 4 pode ter
 * duas ativações: a antiga, no silo 4, e a nova, nos outros. O banco é alcançável pelos dois lados.
 */
final class Failover {
    private Failover() {
    }

    enum Fault { CRASH, PARTITION }

    enum Persist { WRITE_THROUGH, NO_ETAG, PERIODIC_10S }

    static final int SILOS = 5, ACTORS = 1000;
    static final double RATE = 2000;
    static final long S = 1_000_000, HORIZON = 120 * S;
    static final int CRASHED = 2, ISOLATED = 4;
    static final long CRASH_AT = 20 * S, CRASH_DETECT = 30 * S;
    static final long PART_AT = 40 * S, PART_DECLARE = 50 * S, PART_LEARN = 55 * S;

    static final class Act {
        final int silo;
        long value, etag;

        Act(int silo, long value, long etag) {
            this.silo = silo;
            this.value = value;
            this.etag = etag;
        }
    }

    record Result(Fault fault, Persist persist, long requests, long acked, long failGateway, long failUnreachable,
                  long conflicts, long writeConflicts, long lost, int duplicated, long reactivations) {
        long failed() {
            return failGateway + failUnreachable + conflicts;
        }
    }

    static Result run(Fault fault, Persist persist, long seed) {
        Rng rng = new Rng(seed);
        Rng place = new Rng(seed + 1);
        long[] storeVal = new long[ACTORS], storeTag = new long[ACTORS];
        Act[] main = new Act[ACTORS], minor = new Act[ACTORS];
        int[] dir4 = new int[ACTORS];
        boolean[] dup = new boolean[ACTORS];
        for (int a = 0; a < ACTORS; a++) main[a] = new Act(Placement.hashSilo(a, SILOS), 0, 0);
        long requests = 0, acked = 0, failGw = 0, failUnr = 0, failConf = 0, reacts = 0;
        int phase = 0;              // transições já aplicadas
        long nextFlush = 10 * S;
        double clock = 0;
        long[] ctr = new long[1];   // conflitos de ETag em qualquer gravação
        while (true) {
            clock += rng.exp(1e6 / RATE);
            long t = (long) clock;
            if (t >= HORIZON) break;
            int a = rng.nextInt(ACTORS), g = rng.nextInt(SILOS);
            // ---- transições do cenário
            if (fault == Fault.CRASH && phase == 0 && t >= CRASH_DETECT) {
                for (int i = 0; i < ACTORS; i++) if (main[i] != null && main[i].silo == CRASHED) main[i] = null;
                phase = 1;
            }
            if (fault == Fault.PARTITION) {
                if (phase == 0 && t >= PART_AT) {
                    for (int i = 0; i < ACTORS; i++) {
                        dir4[i] = main[i] == null ? -1 : main[i].silo;
                        if (main[i] != null && main[i].silo == ISOLATED) minor[i] = main[i];
                    }
                    phase = 1;
                }
                if (phase == 1 && t >= PART_DECLARE) {
                    for (int i = 0; i < ACTORS; i++) if (main[i] != null && main[i].silo == ISOLATED) main[i] = null;
                    phase = 2;
                }
                if (phase == 2 && t >= PART_LEARN) {
                    for (int i = 0; i < ACTORS; i++) minor[i] = null;   // o silo 4 para; o que não foi gravado se perde
                    phase = 3;
                }
            }
            // ---- gravação periódica
            while (persist == Persist.PERIODIC_10S && t >= nextFlush) {
                for (int i = 0; i < ACTORS; i++) {
                    if (main[i] != null && !alive(fault, main[i].silo, nextFlush)) continue;
                    if (main[i] != null && !write(i, main[i], storeVal, storeTag, true, ctr)) main[i] = null;
                    if (minor[i] != null && minor[i] != main[i] && !write(i, minor[i], storeVal, storeTag, true, ctr)) minor[i] = null;
                }
                nextFlush += 10 * S;
            }
            requests++;
            // ---- roteamento
            Act act = null;
            boolean viaMinority = fault == Fault.PARTITION && g == ISOLATED && t >= PART_AT;
            if (fault == Fault.CRASH && g == CRASHED && t >= CRASH_AT) {
                failGw++;
                continue;
            }
            if (viaMinority) {
                if (t >= PART_LEARN) {          // silo 4 parado: gateway fora
                    failGw++;
                    continue;
                }
                if (dir4[a] != ISOLATED) {      // ator do outro lado da partição
                    failUnr++;
                    continue;
                }
                if (minor[a] == null) {
                    minor[a] = new Act(ISOLATED, storeVal[a], storeTag[a]);
                    reacts++;
                }
                act = minor[a];
            } else {
                if (main[a] != null) {
                    int s = main[a].silo;
                    boolean unreachable = (fault == Fault.CRASH && s == CRASHED && t >= CRASH_AT)
                            || (fault == Fault.PARTITION && s == ISOLATED && t >= PART_AT);
                    if (unreachable) {
                        failUnr++;
                        continue;
                    }
                } else {
                    int s;
                    do {
                        s = place.nextInt(SILOS);
                    } while (!alive(fault, s, t));
                    main[a] = new Act(s, storeVal[a], storeTag[a]);
                    reacts++;
                }
                act = main[a];
            }
            if (minor[a] != null && main[a] != null && minor[a] != main[a]) dup[a] = true;
            // ---- turno: incrementa e grava
            act.value++;
            if (persist == Persist.PERIODIC_10S) {
                acked++;
            } else if (write(a, act, storeVal, storeTag, persist == Persist.WRITE_THROUGH, ctr)) {
                acked++;
            } else {
                failConf++;
                if (main[a] == act) main[a] = null;      // conflito: desativa e recarrega no próximo pedido
                if (minor[a] == act) minor[a] = null;
            }
        }
        // fim: grava o que está na memória dos silos vivos
        if (persist == Persist.PERIODIC_10S) {
            for (int i = 0; i < ACTORS; i++) {
                if (main[i] != null && alive(fault, main[i].silo, HORIZON)) write(i, main[i], storeVal, storeTag, true, ctr);
            }
        }
        long stored = 0;
        int dups = 0;
        for (int i = 0; i < ACTORS; i++) {
            stored += storeVal[i];
            if (dup[i]) dups++;
        }
        return new Result(fault, persist, requests, acked, failGw, failUnr, failConf, ctr[0], acked - stored, dups, reacts);
    }

    static boolean alive(Fault f, int silo, long t) {
        if (f == Fault.CRASH) return !(silo == CRASHED && t >= CRASH_AT);
        return !(silo == ISOLATED && t >= PART_AT);
    }

    /** Grava o valor da ativação; com ETag, só se ninguém gravou desde a última leitura dela. */
    static boolean write(int a, Act act, long[] val, long[] tag, boolean etag, long[] ctr) {
        if (etag && tag[a] != act.etag) {
            ctr[0]++;   // conflitos de gravação (inclusive os da gravação periódica)
            return false;
        }
        val[a] = act.value;
        tag[a]++;
        act.etag = tag[a];
        return true;
    }
}
