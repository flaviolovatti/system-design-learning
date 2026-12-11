package systemdesign.casestudies.scheduler;

import java.util.ArrayList;
import java.util.List;

/**
 * Os três jeitos ingênuos (ou quase) de rodar cron em mais de um servidor, simulados lado a lado.
 *
 *  EVERY_SERVER: o mesmo crontab em cada servidor. Nunca perde um disparo e roda tudo N vezes.
 *  SINGLE:       só um servidor tem o crontab. Roda uma vez, até esse servidor cair: aí não roda.
 *  LEADER:       os servidores disputam um lease (exemplo 12) num banco; só o líder dispara. O próximo
 *                horário de cada job fica no banco, então um líder novo continua de onde o outro parou
 *                (catch-up). Opcional: fencing token, o banco recusa efeitos de quem não é mais o líder.
 *
 * Cada job roda a cada minuto, no segundo :00. O efeito é aplicado na hora em que o job roda.
 */
final class SimpleSchedulers {

    enum Mode { EVERY_SERVER, SINGLE, LEADER }

    static final long MINUTE = 60_000, LEASE_TTL = 10_000, RENEW_EVERY = 3_000, TICK = 1_000;

    record Result(Runs runs, long rejectedByFencing, List<String> timeline) {
    }

    /** Um servidor: pode cair (down) ou congelar (pausa de GC: as ações esperam o fim da pausa). */
    private static final class Server {
        final String name;
        boolean up = true;
        long pausedUntil = -1;
        long leaseToken = -1;          // token do lease que este servidor acha que tem
        long leaseUntil = -1;          // até quando ele acha que é líder (pelo relógio dele)

        Server(String name) {
            this.name = name;
        }
    }

    /** O "banco" compartilhado: dono do lease, token, próximo disparo de cada job e o maior token visto. */
    private static final class Db {
        String holder;
        long holderUntil = -1;
        long token;
        long[] nextFire;
        long highestTokenSeen;
    }

    private final EventLoop loop = new EventLoop();
    private final Mode mode;
    private final int jobs;
    private final long horizon;
    private final boolean fencing;
    private final Runs runs = new Runs(false);
    private final List<Server> servers = new ArrayList<>();
    private final Db db = new Db();
    private final List<String> timeline = new ArrayList<>();
    private long rejected;

    SimpleSchedulers(Mode mode, int jobs, long horizonMs, boolean fencing) {
        this.mode = mode;
        this.jobs = jobs;
        this.horizon = horizonMs;
        this.fencing = fencing;
        for (String n : List.of("A", "B", "C")) servers.add(new Server(n));
        db.nextFire = new long[jobs];
        for (long t = 0; t < horizonMs; t += MINUTE) for (int j = 0; j < jobs; j++) runs.expect(j, t);
    }

    /** Agenda uma ação "no servidor": some se ele estiver fora, espera se ele estiver congelado. */
    private void on(Server s, long at, Runnable r) {
        loop.at(at, () -> {
            if (!s.up) return;
            if (loop.now < s.pausedUntil) {
                on(s, s.pausedUntil, r);
                return;
            }
            r.run();
        });
    }

    void crash(String name, long at, long downFor) {
        Server s = byName(name);
        loop.at(at, () -> { s.up = false; note(at, "✕ servidor " + name + " cai"); });
        loop.at(at + downFor, () -> {
            s.up = true;
            note(at + downFor, "↻ servidor " + name + " volta");
            start(s);
        });
    }

    void pause(String name, long at, long duration) {
        Server s = byName(name);
        loop.at(at, () -> { s.pausedUntil = at + duration; note(at, "⏸ servidor " + name + " congela " + duration / 1000 + " s (pausa de GC)"); });
    }

    Result run() {
        for (Server s : servers) start(s);
        loop.runUntil(horizon + 5 * MINUTE);
        return new Result(runs, rejected, timeline);
    }

    private void start(Server s) {
        switch (mode) {
            case EVERY_SERVER -> scheduleCron(s, nextMinute(loop.now));
            case SINGLE -> { if (s.name.equals("A")) scheduleCron(s, nextMinute(loop.now)); }
            case LEADER -> {
                on(s, loop.now, () -> leaseLoop(s));
                on(s, loop.now, () -> leaderTick(s));
            }
        }
    }

    private static long nextMinute(long t) {
        return (t + MINUTE - 1) / MINUTE * MINUTE;
    }

    // ---------- cron local: dispara cada job no minuto cheio ----------

    private void scheduleCron(Server s, long minute) {
        if (minute >= horizon) return;
        on(s, minute, () -> {
            for (int j = 0; j < jobs; j++) {
                runs.started(j, minute, loop.now);
                runs.applyEffect(j, minute, loop.now);
            }
            scheduleCron(s, minute + MINUTE);
        });
    }

    // ---------- líder com lease ----------

    private void leaseLoop(Server s) {
        long now = loop.now;
        if (s.name.equals(db.holder) && now < db.holderUntil) {
            db.holderUntil = now + LEASE_TTL;                       // renova
            s.leaseUntil = now + LEASE_TTL;
        } else if (db.holder == null || now >= db.holderUntil) {
            db.holder = s.name;                                     // assume, com um token maior
            db.token++;
            db.holderUntil = now + LEASE_TTL;
            s.leaseToken = db.token;
            s.leaseUntil = now + LEASE_TTL;
            note(now, "servidor " + s.name + " vira líder (token " + db.token + ")");
        }
        on(s, now + RENEW_EVERY, () -> leaseLoop(s));
    }

    private void leaderTick(Server s) {
        long now = loop.now;
        if (now < s.leaseUntil) {                                   // "eu sou o líder", pelo que sei
            List<long[]> due = new ArrayList<>();                   // {job, horário agendado} lidos do banco
            for (int j = 0; j < jobs; j++) if (db.nextFire[j] <= now && db.nextFire[j] < horizon) due.add(new long[]{j, db.nextFire[j]});
            if (!due.isEmpty()) {
                long token = s.leaseToken;
                // lê o lote e vai executá-lo; se congelar agora, executa depois sem reler o lease
                on(s, now + 1, () -> executeBatch(s, due, token));
            }
        }
        on(s, now + TICK, () -> leaderTick(s));
    }

    private void executeBatch(Server s, List<long[]> due, long token) {
        long now = loop.now;
        int done = 0, refused = 0;
        for (long[] d : due) {
            int j = (int) d[0];
            long sched = d[1];
            runs.started(j, sched, now);
            if (fencing && token < db.highestTokenSeen) {           // o banco já viu um líder mais novo: recusa
                rejected++;
                refused++;
                continue;
            }
            db.highestTokenSeen = Math.max(db.highestTokenSeen, token);
            runs.applyEffect(j, sched, loop.now);
            db.nextFire[j] = Math.max(db.nextFire[j], sched + MINUTE);
            done++;
        }
        if (refused > 0) note(now, "servidor " + s.name + " (token " + token + ") tenta " + due.size() + " jobs: " + refused + " recusados pelo fencing");
        else if (now - due.get(0)[1] > 2_000) note(now, "servidor " + s.name + " (token " + token + ") executa " + done + " jobs atrasados (agendados para " + clock(due.get(0)[1]) + ")");
    }

    private Server byName(String n) {
        return servers.stream().filter(s -> s.name.equals(n)).findFirst().orElseThrow();
    }

    private void note(long t, String s) {
        timeline.add(String.format("%s  %s", clock(t), s));
    }

    static String clock(long t) {
        long s = t / 1000;
        return String.format("%02d:%02d:%02d,%d", s / 3600, s / 60 % 60, s % 60, t % 1000 / 100);
    }
}
