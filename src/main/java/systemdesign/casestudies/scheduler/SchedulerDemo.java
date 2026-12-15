package systemdesign.casestudies.scheduler;

import static systemdesign.common.Console.title;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Estudo de caso: agendador distribuído de jobs (cron distribuído), em 8 cenários.
 * Acompanhe a saída junto com docs/casestudies/50-distributed-scheduler.html.
 */
public class SchedulerDemo {

    static final long SEC = 1_000, MIN = 60 * SEC, HOUR = 60 * MIN;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_naiveDesigns();
        scenario3_queueWithWorkers();
        scenario4_longJobs();
        scenario5_misfire();
        scenario6_midnightPeak();
        scenario7_pollingVsWheel();
        scenario8_daylightSaving();
    }

    /** Quantos disparos por segundo um agendador de 10 milhões de jobs precisa aguentar. */
    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas: 10 milhões de jobs agendados");
        long daily = 6_000_000, hourly = 3_000_000, once = 1_000_000;
        long firesPerDay = daily + hourly * 24 + once;
        System.out.printf("  %s diários (faturas, relatórios) · %s de hora em hora · %s de uma vez só por dia (lembretes)%n", fmt(daily), fmt(hourly), fmt(once));
        System.out.printf("  disparos por dia: %s → média de %s por segundo%n", fmt(firesPerDay), fmt(firesPerDay / 86_400));
        System.out.printf("  se todo diário for \"0 0 * * *\" e todo horário \"0 * * * *\": %s disparos no segundo 00:00:00%n", fmt(daily + hourly));
        System.out.printf("  na virada de cada hora: %s no mesmo segundo%n", fmt(hourly));
        System.out.printf("  tabela de próximos disparos: %s linhas × ~200 B = %.1f GB · histórico de execuções: %.1f GB por dia (~100 B por execução)%n",
                fmt(daily + hourly + once), (daily + hourly + once) * 200 / 1e9, firesPerDay * 100 / 1e9);
        System.out.println("  » A média (~900/s) é fácil. O difícil é o segundo 00:00:00, e garantir que cada disparo rode uma vez, mesmo com falhas.");
    }

    /** Cron em todos, cron num só, líder com lease: 1.000 jobs por minuto, 2 horas, servidor A cai por 10 min. */
    static void scenario2_naiveDesigns() {
        title("Cenário 2 — Três desenhos com 3 servidores (1.000 jobs por minuto, 2 h; o servidor A cai às 00:29:59,5 por 10 min)");
        System.out.printf("  %-26s %12s %12s %12s %12s %12s%n", "", "esperados", "efeitos", "duplicados", "perdidos", "atraso máx.");
        for (SimpleSchedulers.Mode m : SimpleSchedulers.Mode.values()) {
            SimpleSchedulers s = new SimpleSchedulers(m, 1_000, 2 * HOUR, false);
            s.crash("A", 29 * MIN + 59_500, 10 * MIN);
            SimpleSchedulers.Result r = s.run();
            String name = switch (m) { case EVERY_SERVER -> "cron em cada servidor"; case SINGLE -> "cron só no servidor A"; case LEADER -> "líder com lease (catch-up)"; };
            System.out.printf("  %-26s %12s %12s %12s %12s %10.1f s%n", name, fmt(r.runs().expectedCount()), fmt(r.runs().totalExecutions() - r.runs().duplicateExecutions() + r.runs().duplicateEffects()),
                    fmt(r.runs().duplicateEffects()), fmt(r.runs().lost()), r.runs().latenessPercentile(1.0) / 1000.0);
            if (m == SimpleSchedulers.Mode.LEADER) r.timeline().forEach(l -> System.out.println("      " + l));
        }
        System.out.println();
        System.out.println("  O líder A congela 15 s (pausa de GC) às 00:51:00, logo depois de ler o lote do minuto:");
        for (boolean fencing : new boolean[]{false, true}) {
            SimpleSchedulers s = new SimpleSchedulers(SimpleSchedulers.Mode.LEADER, 1_000, 2 * HOUR, fencing);
            s.pause("A", 51 * MIN + 1, 15 * SEC);
            SimpleSchedulers.Result r = s.run();
            System.out.printf("  %-26s duplicados %5s · recusados pelo fencing %5s · perdidos %s%n", fencing ? "com fencing token" : "sem fencing",
                    fmt(r.runs().duplicateEffects()), fmt(r.rejectedByFencing()), fmt(r.runs().lost()));
            if (!fencing) r.timeline().forEach(l -> System.out.println("      " + l));
        }
        System.out.println("  » Cron em cada servidor roda tudo 3 vezes. Em um só, a queda perde 10 minutos de disparos.");
        System.out.println("  » O líder com lease não perde nem duplica numa queda, mas duplica numa pausa: o líder antigo não sabe que deixou de ser.");
        System.out.println("  » O fencing token (exemplo 12) resolve: quem grava o efeito recusa o token velho.");
    }

    /** A fila particionada com workers e leases, com dois workers caindo no meio. */
    static void scenario3_queueWithWorkers() {
        title("Cenário 3 — Fila de disparos em 8 shards, 4 workers, lease de 30 s + heartbeat (20 mil jobs de 2 a 20 s em 30 min; workers 1 e 2 caem)");
        System.out.printf("  %-22s %10s %10s %10s %10s %9s %11s %11s %11s%n", "", "esperados", "execuções", "rodou 2×", "efeito 2×", "perdidos", "efeito p50", "efeito p99", "efeito máx.");
        for (boolean idem : new boolean[]{false, true}) {
            QueueScheduler q = new QueueScheduler(4, 8, 30 * SEC, true, idem, 100);
            Random r = new Random(11);
            for (int j = 0; j < 20_000; j++) q.add(j, r.nextInt((int) (30 * MIN)), 2_000 + r.nextInt(18_000));
            q.crashWorker(1, 10 * MIN);
            q.crashWorker(2, 20 * MIN);
            q.run(40 * MIN);
            Runs x = q.runs;
            System.out.printf("  %-22s %10s %10s %10s %10s %9s %9.1f s %9.1f s %9.1f s%n", idem ? "com idempotência" : "sem idempotência",
                    fmt(x.expectedCount()), fmt(x.totalExecutions()), fmt(x.duplicateExecutions()), fmt(x.duplicateEffects()), fmt(x.lost()),
                    x.effectLatenessPercentile(0.5) / 1000.0, x.effectLatenessPercentile(0.99) / 1000.0, x.effectLatenessPercentile(1.0) / 1000.0);
            if (idem) System.out.printf("  reivindicações de leases vencidos: %s · UPDATEs condicionais: %s%n", fmt(q.reclaims), fmt(q.claimsUpdate));
        }
        System.out.println("  » Os jobs que estavam rodando no worker que caiu rodam de novo quando o lease vence: at-least-once.");
        System.out.println("  » Com a chave (job, horário agendado) no efeito, a segunda execução vira no-op: o efeito acontece uma vez.");
    }

    /** Jobs longos: sem renovar o lease, outro worker rouba o job no meio. */
    static void scenario4_longJobs() {
        title("Cenário 4 — Jobs longos (média de 20 s, até 5 min) com lease de 30 s; 2 mil jobs, 4 workers, idempotência ligada");
        System.out.printf("  %-34s %12s %12s %17s %12s %12s%n", "", "roubados", "rodou 2×", "trabalho jogado", "efeito 2×", "renovações");
        Object[][] cfgs = {{"lease 30 s, sem heartbeat", 30 * SEC, false}, {"lease 30 s, heartbeat a cada 10 s", 30 * SEC, true}, {"lease 10 min, sem heartbeat", 10 * MIN, false}};
        for (Object[] c : cfgs) {
            QueueScheduler q = new QueueScheduler(4, 8, (long) c[1], (boolean) c[2], true, 50);
            addLongJobs(q);
            q.run(60 * MIN);
            System.out.printf("  %-34s %12s %12s %,13.1f min %12s %12s%n", c[0], fmt(q.reclaims), fmt(q.runs.duplicateExecutions()), q.runs.wastedWorkMs / 60_000.0,
                    fmt(q.runs.duplicateEffects()), fmt(q.heartbeats));
        }
        System.out.println();
        System.out.println("  E se um worker cai às 00:10:00 com jobs rodando? Quanto tempo os disparos dele ficam presos:");
        Object[][] crash = {{"lease 30 s + heartbeat", 30 * SEC, true}, {"lease 10 min, sem heartbeat", 10 * MIN, false}};
        for (Object[] c : crash) {
            QueueScheduler q = new QueueScheduler(4, 8, (long) c[1], (boolean) c[2], true, 50);
            addLongJobs(q);
            q.crashWorker(0, 10 * MIN);
            q.run(60 * MIN);
            System.out.printf("  %-30s reivindicados: %s · atraso extra máximo até concluir: %5.1f min · perdidos: %s%n", c[0], fmt(q.reclaims), q.maxExtraDelayMs / 60_000.0, fmt(q.runs.lost()));
        }
        System.out.println("  » Lease curto sem heartbeat: todo job mais longo que o lease é roubado e roda duas vezes ao mesmo tempo.");
        System.out.println("  » Lease longo evita o roubo, mas um worker morto segura os jobs dele até o lease vencer. Heartbeat dá as duas coisas.");
    }

    static void addLongJobs(QueueScheduler q) {
        Random r = new Random(13);
        for (int j = 0; j < 2_000; j++) {
            long d = Math.min(5 * MIN, (long) (-Math.log(1 - r.nextDouble()) * 20 * SEC));
            q.add(j, r.nextInt((int) (30 * MIN)), d);
        }
    }

    /** O agendador ficou 3 h fora: o que fazer com os disparos que passaram? */
    static void scenario5_misfire() {
        title("Cenário 5 — Disparos perdidos numa queda de 3 h (02:00 às 05:00): catch-up × uma vez × pular");
        String[] jobs = {"a cada minuto (healthcheck)", "de hora em hora (relatório)", "diário às 03:00 (fatura)"};
        long[] periods = {MIN, HOUR, 24 * HOUR};
        long[] offsets = {0, 0, 3 * HOUR};
        long down = 2 * HOUR, up = 5 * HOUR;
        System.out.printf("  %-30s %18s %16s %22s%n", "", "catch-up (todos)", "rodar uma vez", "pular");
        for (int i = 0; i < jobs.length; i++) {
            long missed = 0;
            for (long t = offsets[i]; t <= 24 * HOUR; t += periods[i]) if (t > down && t <= up) missed++;
            System.out.printf("  %-30s %18s %16s %22s%n", jobs[i], fmt(missed) + " na volta", missed > 0 ? "1 na volta" : "0", "0 (espera o próximo)");
        }
        System.out.println("  » Catch-up de um job de minuto dispara 180 execuções juntas na volta, e um healthcheck de 3 h atrás não serve para nada.");
        System.out.println("  » Pular a fatura das 03:00 é pior: ninguém é cobrado. Cada job declara a sua política (o misfire do Quartz).");
    }

    /** Todos os diários à meia-noite: a fila explode sem jitter. */
    static void scenario6_midnightPeak() {
        title("Cenário 6 — O pico da meia-noite: 1 milhão de jobs \"0 0 * * *\", capacidade de 2.000 execuções por segundo");
        System.out.printf("  %-34s %14s %12s %12s %12s %14s%n", "", "pico de chegada", "fila máx.", "atraso p50", "atraso p99", "terminou em");
        long[] spreads = {0, 15 * 60, 60 * 60};
        for (long spread : spreads) {
            int n = 1_000_000, cap = 2_000;
            int horizon = (int) Math.max(spread, 1) + 2_000;
            long[] arrivals = new long[horizon];
            for (int j = 0; j < n; j++) arrivals[spread == 0 ? 0 : (int) Math.floorMod(mix(j), spread)]++;
            long queue = 0, maxQ = 0, peak = Arrays.stream(arrivals).max().orElse(0), last = 0;
            List<long[]> started = new ArrayList<>();                 // {segundo de chegada, quantos}, FIFO
            long[] latHist = new long[horizon + 1];
            java.util.ArrayDeque<long[]> fifo = new java.util.ArrayDeque<>();
            for (int s = 0; s < horizon; s++) {
                if (arrivals[s] > 0) fifo.add(new long[]{s, arrivals[s]});
                queue += arrivals[s];
                long budget = cap;
                while (budget > 0 && !fifo.isEmpty()) {
                    long[] h = fifo.peek();
                    long take = Math.min(budget, h[1]);
                    latHist[s - (int) h[0]] += take;
                    h[1] -= take;
                    budget -= take;
                    queue -= take;
                    if (h[1] == 0) fifo.poll();
                    last = s;
                }
                maxQ = Math.max(maxQ, queue);
            }
            String label = spread == 0 ? "sem jitter (todos às 00:00:00)" : "jitter por hash em " + spread / 60 + " min";
            System.out.printf("  %-34s %11s/s %12s %10s s %10s s %12s%n", label, fmt(peak), fmt(maxQ), pct(latHist, n, 0.5), pct(latHist, n, 0.99), clock(last));
        }
        System.out.println("  » Sem jitter, o último job da meia-noite roda 8 minutos depois, e a fila chega a 1 milhão.");
        System.out.println("  » Espalhar pelo hash do id mantém cada job sempre no mesmo segundo (previsível) e a chegada abaixo da capacidade.");
    }

    static long pct(long[] hist, long total, double p) {
        long acc = 0;
        for (int i = 0; i < hist.length; i++) {
            acc += hist[i];
            if (acc >= p * total) return i;
        }
        return hist.length;
    }

    static long mix(long x) {
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        return x;
    }

    /** Consultar o banco a cada segundo × carregar os próximos minutos numa timing wheel. */
    static void scenario7_pollingVsWheel() {
        title("Cenário 7 — Os próximos disparos: consultar o banco a cada 1 s × timing wheel na memória (100 mil disparos num dia, por shard)");
        Random r = new Random(17);
        int n = 100_000;
        long[] fires = new long[n];
        for (int i = 0; i < n; i++) fires[i] = (long) (r.nextDouble() * 24 * HOUR);
        double pollDelay = 0, wheelDelay = 0;
        long pollPhase = 437, tick = 100;
        for (long f : fires) {
            long nextPoll = Math.floorDiv(f - pollPhase + SEC - 1, SEC) * SEC + pollPhase;
            pollDelay += nextPoll - f;
            long nextTick = (f + tick - 1) / tick * tick;
            wheelDelay += nextTick - f;
        }
        long pollQueries = 24 * 3600, wheelQueries = 24 * 60;
        System.out.printf("  %-44s %14s %16s%n", "", "consultas/dia", "atraso médio");
        System.out.printf("  %-44s %14s %13.0f ms%n", "SELECT ... WHERE proximo <= now() a cada 1 s", fmt(pollQueries), pollDelay / n);
        System.out.printf("  %-44s %14s %13.0f ms%n", "carrega os próximos 2 min a cada 1 min + roda", fmt(wheelQueries), wheelDelay / n);
        System.out.println("  » Os mesmos disparos saem do banco nos dois casos. A roda (exemplo 31) troca 86.400 consultas por 1.440 e tem tick de 100 ms.");
        System.out.println("  » O preço: um disparo criado para daqui a 30 s precisa entrar também na roda de quem é dono do shard, não só no banco.");
    }

    /** Horário de verão: um job das 02:30 que não existe e um das 01:30 que acontece duas vezes. */
    static void scenario8_daylightSaving() {
        title("Cenário 8 — Fusos e horário de verão (America/New_York, 2026)");
        ZoneId ny = ZoneId.of("America/New_York");
        DateTimeFormatter f = DateTimeFormatter.ofPattern("dd/MM HH:mm xxx");
        ZonedDateTime spring = ZonedDateTime.of(LocalDateTime.of(2026, 3, 8, 2, 30), ny);
        System.out.printf("  08/03: \"30 2 * * *\" → 02:30 não existe (02:00 vira 03:00); java.time resolve para %s%n", spring.format(f));
        System.out.printf("  checador ingênuo \"a hora local é 02:30?\" a cada minuto em 08/03: %d disparos%n", naiveMatches(ny, 2026, 3, 8, 2, 30));
        System.out.printf("  01/11: \"30 1 * * *\" → 01:30 acontece duas vezes; checador ingênuo: %d disparos%n", naiveMatches(ny, 2026, 11, 1, 1, 30));
        ZonedDateTime first = ZonedDateTime.ofLocal(LocalDateTime.of(2026, 11, 1, 1, 30), ny, null);
        System.out.printf("  01/11: as duas 01:30 são %s e %s%n", first.format(f), first.withLaterOffsetAtOverlap().format(f));
        Instant utc = Instant.parse("2026-03-07T06:30:00Z"), utc2 = Instant.parse("2026-03-09T06:30:00Z");
        System.out.printf("  agendado em UTC (06:30Z): em 07/03 roda às %s, em 09/03 às %s local%n", utc.atZone(ny).format(f), utc2.atZone(ny).format(f));
        System.out.println("  » Guardar o próximo disparo como instante em UTC, calculado pelas regras do fuso do usuário, e decidir explicitamente");
        System.out.println("    o que fazer no buraco (rodar às 03:30) e na sobreposição (rodar só na primeira 01:30).");
    }

    static int naiveMatches(ZoneId zone, int y, int m, int d, int hh, int mm) {
        Instant start = ZonedDateTime.of(LocalDateTime.of(y, m, d, 0, 0), zone).toInstant();
        int hits = 0;
        for (int i = 0; i < 26 * 60; i++) {
            ZonedDateTime z = start.plusSeconds(60L * i).atZone(zone);
            if (z.getDayOfMonth() == d && z.getHour() == hh && z.getMinute() == mm) hits++;
        }
        return hits;
    }

    static String clock(long seconds) {
        return String.format("%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
