package systemdesign.messaging.timingwheel;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Demo de timing wheel em 7 cenários.
 * Acompanhe a saída junto com docs/messaging/31-timing-wheel.html.
 */
public class TimingWheelDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        List<Workload.Result> base = scenario1_theProblem();
        scenario2_insideTheWheel();
        scenario3_precision();
        scenario4_longDeadlines();
        scenario5_emptyTicks();
        scenario6_cancellation(base);
        scenario7_delayQueue();
    }

    /** 5 mil requisições por segundo, cada uma com timeout de 30 s, 99% respondem antes. */
    static List<Workload.Result> scenario1_theProblem() {
        title("Cenário 1 — Timeouts de requisição: 5.000/s por 60 s, timeout de 30 s, 99% respondem antes e cancelam");
        List<Supplier<TimerService>> impls = List.of(SortedListTimer::new, () -> new HeapTimer(false), () -> new HeapTimer(true),
                () -> new SimpleWheel(1, 512), () -> new HierarchicalWheel(1, 20, 0));
        List<Workload.Result> out = new ArrayList<>();
        for (int load = 0; load < 2; load++) {
            long min = load == 0 ? 30_000 : 1_000, max = 30_000;
            System.out.println(load == 0 ? "  a) todos com timeout de 30 s (cada prazo novo é o maior de todos):"
                    : "  b) timeouts variados, de 1 a 30 s (TTLs, retries, prazos por cliente):");
            System.out.printf("  %-30s %16s %16s %14s %12s%n", "estrutura", "passos/timer", "pico guardados", "disparados", "tempo*");
            for (Supplier<TimerService> s : impls) {
                Workload.Result r = Workload.requests(s.get(), 5, 60_000, min, max, 0.99, 7);
                if (load == 0) out.add(r);
                System.out.printf("  %-30s %16.1f %16s %14s %9.0f ms%n", r.name(), r.opsPerTimer(), fmt(r.peakStored()), fmt(r.fired()), r.wallMs());
            }
            if (load == 0) {
                Workload.Result any = out.get(0);
                System.out.printf("  %s timers agendados · %s cancelados (%.1f%%) · %s disparados%n%n", fmt(any.scheduled()), fmt(any.cancelled()),
                        100.0 * any.cancelled() / any.scheduled(), fmt(any.fired()));
            }
        }
        System.out.println("  c) como (b), com 10x mais carga: 50.000/s por 20 s (1 milhão de timers):");
        System.out.printf("  %-30s %16s %16s%n", "estrutura", "passos/timer", "pico guardados");
        for (Supplier<TimerService> s : impls.subList(1, impls.size())) {
            Workload.Result r = Workload.requests(s.get(), 50, 20_000, 1_000, 30_000, 0.99, 9);
            System.out.printf("  %-30s %16.1f %16s%n", r.name(), r.opsPerTimer(), fmt(r.peakStored()));
        }
        System.out.println("  * tempo de CPU nesta máquina; varia de execução para execução. Os passos são a medida estável.");
        System.out.println("  » A lista ordenada desloca milhares de elementos a cada timer novo.");
        System.out.println("  » O heap com índice é barato na média: inserir sobe poucos níveis; o log n aparece ao tirar o topo.");
        System.out.println("    A roda não ganha na média: ganha por ser O(1) sempre, cancelar sem lixo e não comparar timers entre si.");
        return out;
    }

    /** Uma roda de 8 buckets de 100 ms, passo a passo. */
    static void scenario2_insideTheWheel() {
        title("Cenário 2 — Por dentro: roda simples de 8 buckets × 100 ms (uma volta = 800 ms)");
        SimpleWheel w = new SimpleWheel(100, 8);
        long[] deadlines = {250, 730, 1500, 2420};
        List<TimerTask> ts = new ArrayList<>();
        for (int i = 0; i < deadlines.length; i++) {
            long d = deadlines[i];
            TimerTask t = w.schedule(i, d, null);
            ts.add(t);
            long tick = -Math.floorDiv(-d, 100);
            System.out.printf("  agenda T%d para %4d ms → tick %2d → bucket %d, rounds %d%n", i, d, tick, tick % 8, t.rounds);
        }
        for (long now = 100; now <= 2500; now += 100) {
            if (now == 300) {
                w.cancel(ts.get(1));
                System.out.println("  t= 300 ms  T1 cancelado (a resposta chegou): sai da lista do bucket 0 em O(1)");
            }
            long[] roundsBefore = ts.stream().mapToLong(x -> x.rounds).toArray();
            w.advanceTo(now);
            for (TimerTask t : ts) {
                if (t.fired && t.firedAt == now) {
                    System.out.printf("  t=%4d ms  ponteiro no bucket %d → T%d dispara (prazo %d ms, atraso %d ms)%n", now, (now / 100) % 8, t.id, t.deadline, t.firedAt - t.deadline);
                } else if (!t.fired && t.rounds < roundsBefore[(int) t.id]) {
                    System.out.printf("  t=%4d ms  ponteiro no bucket %d → T%d ainda não: rounds %d → %d%n", now, (now / 100) % 8, t.id, roundsBefore[(int) t.id], t.rounds);
                }
            }
        }
        System.out.printf("  %d ticks visitados, %d visitas a timers, %d passos no total%n", w.tickVisits(), w.entryVisits(), w.ops());
        System.out.println("  » Cada timer dispara no primeiro tick depois do prazo: o atraso fica entre 0 e 1 tick.");
    }

    /** O tamanho do tick troca precisão por trabalho. */
    static void scenario3_precision() {
        title("Cenário 3 — Precisão × trabalho: 20 mil timers com prazos aleatórios em 60 s");
        System.out.printf("  %-12s %14s %14s %16s %14s%n", "tick", "atraso médio", "atraso máximo", "ticks visitados", "passos/timer");
        for (long tick : new long[]{1, 10, 100, 1000}) {
            SimpleWheel w = new SimpleWheel(tick, (int) Math.max(8, 61_000 / tick + 1));   // uma volta cobre os 60 s: sem rounds
            Random rnd = new Random(3);
            List<TimerTask> all = new ArrayList<>();
            for (int i = 0; i < 20_000; i++) all.add(w.schedule(i, 1 + rnd.nextInt(60_000), null));
            for (long now = 0; now <= 61_000; now++) w.advanceTo(now);
            Workload.Result r = Workload.summarize(w.name(), w.ops(), 0, all, 0);
            System.out.printf("  %-12s %11.1f ms %11d ms %16s %14.1f%n", tick + " ms", r.avgDelayMs(), r.maxDelayMs(), fmt(w.tickVisits()), r.opsPerTimer());
        }
        System.out.println("  » O atraso médio é cerca de meio tick, e nunca passa de um tick.");
        System.out.println("  » Tick fino = mais precisão e mais ticks para visitar. Para timeouts de rede, 10 a 100 ms costumam bastar (o Netty usa 100 ms).");
    }

    /** Prazos longos: roda simples com voltas × roda gigante × roda hierárquica. */
    static void scenario4_longDeadlines() {
        title("Cenário 4 — Prazos longos: 100 mil timers de 1 a 60 s, tick de 1 ms, todos disparam");
        System.out.printf("  %-36s %10s %18s %14s %12s%n", "estrutura", "buckets", "visitas por timer", "passos/timer", "atraso máx.");
        for (int variant = 0; variant < 3; variant++) {
            TimerService s = variant == 0 ? new SimpleWheel(1, 512) : variant == 1 ? new SimpleWheel(1, 65_536) : new HierarchicalWheel(1, 20, 0);
            Random rnd = new Random(4);
            List<TimerTask> all = new ArrayList<>();
            for (int i = 0; i < 100_000; i++) all.add(s.schedule(i, 1_000 + rnd.nextInt(59_001), null));
            for (long now = 0; now <= 60_100; now++) s.advanceTo(now);
            Workload.Result r = Workload.summarize(s.name(), s.ops(), 0, all, 0);
            String buckets, visits;
            if (s instanceof SimpleWheel w) {
                buckets = fmt(w.buckets());
                visits = String.format("%.1f", (double) w.entryVisits() / all.size());
            } else {
                HierarchicalWheel h = (HierarchicalWheel) s;
                buckets = fmt(h.totalBuckets()) + " (" + h.levels() + " níveis)";
                visits = String.format("%.1f cascatas", (double) h.cascades() / all.size());
            }
            System.out.printf("  %-36s %10s %18s %14.1f %9d ms%n", s.name(), buckets, visits, r.opsPerTimer(), r.maxDelayMs());
        }
        System.out.println("  » Com 512 buckets, um prazo de 30 s dá ~58 voltas: o timer é visitado em toda volta só para decrementar rounds.");
        System.out.println("  » Com 65.536 buckets cada timer é visitado uma vez, mas a roda precisa de um bucket por milissegundo de alcance.");
        System.out.println("  » A hierárquica cobre 160 s com 80 buckets; cada timer desce algumas rodas (cascatas) até o nível de 1 ms.");
    }

    /** Poucos timers espalhados no tempo: a roda simples visita todo tick; a do Kafka pula para o próximo bucket. */
    static void scenario5_emptyTicks() {
        title("Cenário 5 — Ticks vazios: 100 timers espalhados por 1 hora, tick de 1 ms");
        Random rnd = new Random(5);
        long[] deadlines = new long[100];
        for (int i = 0; i < deadlines.length; i++) deadlines[i] = 1 + rnd.nextInt(3_600_000);

        SimpleWheel w = new SimpleWheel(1, 512);
        List<TimerTask> a = new ArrayList<>();
        for (int i = 0; i < deadlines.length; i++) a.add(w.schedule(i, deadlines[i], null));
        for (long now = 0; now <= 3_600_000; now++) w.advanceTo(now);   // uma thread que acorda a cada tick
        Workload.Result ra = Workload.summarize(w.name(), w.ops(), 0, a, 0);

        HierarchicalWheel h = new HierarchicalWheel(1, 20, 0);
        List<TimerTask> b = new ArrayList<>();
        for (int i = 0; i < deadlines.length; i++) b.add(h.schedule(i, deadlines[i], null));
        long wakeups = 0;
        while (h.nextExpiration() >= 0) {                                 // dorme até o próximo bucket ocupado vencer
            h.advanceTo(h.nextExpiration());
            wakeups++;
        }
        Workload.Result rb = Workload.summarize(h.name(), h.ops(), 0, b, 0);

        System.out.printf("  %-34s %14s %16s %12s %12s%n", "", "acordou", "passos no total", "disparados", "atraso máx.");
        System.out.printf("  %-34s %14s %16s %12d %9d ms%n", "roda simples, tick a tick", fmt(w.tickVisits()) + "×", fmt(ra.ops()), ra.fired(), ra.maxDelayMs());
        System.out.printf("  %-34s %14s %16s %12d %9d ms%n", "hierárquica + fila de buckets", fmt(wakeups) + "×", fmt(rb.ops()), rb.fired(), rb.maxDelayMs());
        System.out.printf("  buckets que venceram na hierárquica: %d (cada timer passa por alguns níveis antes de disparar)%n", h.bucketPolls());
        System.out.println("  » 3,6 milhões de ticks para 100 disparos: quase todo o trabalho da roda simples é olhar buckets vazios.");
        System.out.println("  » O Kafka põe só os buckets ocupados numa DelayQueue e a thread dorme até o próximo vencer.");
    }

    /** A maioria dos timeouts nunca dispara: cancelar precisa ser barato, em tempo e em memória. */
    static void scenario6_cancellation(List<Workload.Result> base) {
        title("Cenário 6 — Cancelar: o caso comum (mesma carga do cenário 1)");
        System.out.printf("  %-30s %16s %20s%n", "estrutura", "pico guardados", "passos/timer");
        int live = base.stream().filter(r -> r.name().equals("heap (cancelar removendo)")).findFirst().orElseThrow().peakStored();
        for (Workload.Result r : base) {
            if (r.name().startsWith("lista")) continue;
            System.out.printf("  %-30s %16s %20.1f%n", r.name(), fmt(r.peakStored()), r.opsPerTimer());
        }
        Workload.Result lazy = base.stream().filter(r -> r.name().equals("heap (cancelar marcando)")).findFirst().orElseThrow();
        System.out.printf("  heap marcando: %s timers guardados no pico, %.0fx os %s que estavam vivos de verdade%n",
                fmt(lazy.peakStored()), (double) lazy.peakStored() / live, fmt(live));
        System.out.println("  » Marcar como cancelado é barato na hora, mas o lixo fica no heap até o prazo de 30 s chegar.");
        System.out.println("  » No ScheduledThreadPoolExecutor isso é o padrão; setRemoveOnCancelPolicy(true) troca para remover.");
        System.out.println("  » Na roda, cancelar é tirar da lista ligada do bucket: O(1), sem lixo.");
    }

    /** Uma fila com atraso (retries com backoff) em cima da roda hierárquica. */
    static void scenario7_delayQueue() {
        title("Cenário 7 — Fila com atraso: 3 mensagens que falham e voltam com backoff exponencial");
        HierarchicalWheel h = new HierarchicalWheel(1, 20, 0);
        long[] now = {0};
        int[] attempts = new int[3];
        List<String> log = new ArrayList<>();
        Runnable[] deliver = new Runnable[3];
        Random rnd = new Random(8);
        for (int m = 0; m < 3; m++) {
            int msg = m;
            deliver[m] = () -> {
                attempts[msg]++;
                boolean ok = attempts[msg] == 2 + msg;                     // a mensagem m funciona na tentativa m+2
                log.add(String.format("  t=%5d ms  msg-%d tentativa %d → %s", now[0], msg, attempts[msg], ok ? "OK" : "falhou"));
                if (!ok) {
                    long backoff = 100L << (attempts[msg] - 1);            // 100, 200, 400 ms...
                    long jitter = rnd.nextInt((int) (backoff / 4) + 1);
                    h.schedule(msg, now[0] + backoff + jitter, deliver[msg]);
                    log.add(String.format("                reagendada para daqui a %d ms (%d + jitter %d)", backoff + jitter, backoff, jitter));
                }
            };
            h.schedule(m, 10 * m + 1, deliver[m]);
        }
        while (h.nextExpiration() >= 0) {
            now[0] = h.nextExpiration();
            h.advanceTo(now[0]);
        }
        log.forEach(System.out::println);
        System.out.println("  » Uma delay queue é um timer cuja ação é \"entregar a mensagem\". Retries com backoff (exemplo 08) viram timers.");
        System.out.println("  » Filas reais fazem isso por mensagem: visibility timeout no SQS (exemplo 13), delay level no RocketMQ.");
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
