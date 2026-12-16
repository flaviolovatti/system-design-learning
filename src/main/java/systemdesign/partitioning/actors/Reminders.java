package systemdesign.partitioning.actors;

import java.util.ArrayList;
import java.util.List;

/**
 * Cenário 7: timer × reminder para uma tarefa diária.
 *
 * <p>1.000 atores em 4 silos, cada um com uma tarefa por dia num horário próprio, por 3 dias (3.000
 * esperadas). Cada ator recebe uma chamada a cada 6 h em média (Poisson) e sai da memória depois de 15 min
 * ocioso (premissa). Em 36 h o silo 1 cai; a detecção leva 10 s. Timer: registrado ao ativar, vive só na
 * ativação. Reminder: gravado numa tabela; dispara mesmo com o ator inativo e o ativa.
 */
final class Reminders {
    private Reminders() {
    }

    enum Mode { TIMER, TIMER_KEEP_ALIVE, REMINDER }

    static final int ACTORS = 1000, SILOS = 4, CRASHED = 1;
    static final long MIN = 60_000_000L, H = 60 * MIN, DAY = 24 * H, HORIZON = 3 * DAY;
    static final long IDLE = 15 * MIN, CRASH_AT = 36 * H, DETECT = 10_000_000L;

    record Result(Mode mode, int expected, int executed, int missed, int missedBeforeFirstCall, int late, int coldByReminder, double avgResident) {
    }

    static Result run(Mode mode, long seed) {
        Rng rng = new Rng(seed);
        int executed = 0, expected = 0, late = 0, coldByRem = 0, beforeFirst = 0;
        double activeTime = 0;
        for (int a = 0; a < ACTORS; a++) {
            long offset = (long) (rng.nextDouble() * DAY);
            List<Long> calls = new ArrayList<>();
            double t = 0;
            while (true) {
                t += rng.exp(6.0 * H);
                if (t >= HORIZON) break;
                calls.add((long) t);
            }
            boolean onCrashed = Placement.hashSilo(a, SILOS) == CRASHED;
            long[] jobs = {offset, offset + DAY, offset + 2 * DAY};
            expected += jobs.length;
            // intervalos em que a ativação existe
            List<long[]> act = new ArrayList<>();
            if (mode == Mode.TIMER_KEEP_ALIVE) {
                long start = -1;
                for (long c : calls) {
                    if (start < 0) start = c;
                    else if (onCrashed && start < CRASH_AT && c >= CRASH_AT) {
                        act.add(new long[]{start, CRASH_AT});
                        start = c;
                    }
                }
                if (start >= 0) act.add(new long[]{start, onCrashed && start < CRASH_AT ? CRASH_AT : HORIZON});
            } else {
                List<Long> uses = new ArrayList<>(calls);
                if (mode == Mode.REMINDER) {
                    for (long j : jobs) uses.add(j);
                    uses.sort(null);
                }
                for (long u : uses) {
                    long end = Math.min(HORIZON, u + IDLE);
                    if (onCrashed && u < CRASH_AT && end > CRASH_AT) end = CRASH_AT;
                    if (!act.isEmpty() && act.get(act.size() - 1)[1] >= u && !(onCrashed && u >= CRASH_AT && act.get(act.size() - 1)[1] <= CRASH_AT)) {
                        act.get(act.size() - 1)[1] = Math.max(act.get(act.size() - 1)[1], end);
                    } else {
                        act.add(new long[]{u, end});
                    }
                }
            }
            for (long[] iv : act) activeTime += iv[1] - iv[0];
            for (long j : jobs) {
                if (mode == Mode.REMINDER) {
                    executed++;
                    boolean ownerDown = onCrashed && j >= CRASH_AT && j < CRASH_AT + DETECT;
                    if (ownerDown) late++;
                    boolean wasActive = false;
                    for (long c : calls) if (c <= j && j < c + IDLE && !(onCrashed && c < CRASH_AT && j >= CRASH_AT)) wasActive = true;
                    if (!wasActive) coldByRem++;
                } else {
                    boolean ran = false;
                    for (long[] iv : act) {
                        if (iv[0] <= j && j < iv[1]) {
                            ran = true;
                            break;
                        }
                    }
                    if (ran) executed++;
                    else if (calls.isEmpty() || j < calls.get(0)) beforeFirst++;
                }
            }
        }
        return new Result(mode, expected, executed, expected - executed, beforeFirst, late, coldByRem, activeTime / HORIZON);
    }
}
