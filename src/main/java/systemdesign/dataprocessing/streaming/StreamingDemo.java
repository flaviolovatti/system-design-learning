package systemdesign.dataprocessing.streaming;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Demo de stream processing com janelas e watermarks em 7 cenários.
 * Acompanhe a saída junto com docs/dataprocessing/37-stream-windows-watermarks.html.
 */
public class StreamingDemo {

    static final long MIN = 60_000, ANALYZED = 10 * MIN;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_eventVsProcessingTime();
        scenario2_disorder();
        scenario3_windowTypes();
        scenario4_watermarkTradeoff();
        scenario5_allowedLateness();
        scenario6_incrementalState();
        scenario7_checkpoints();
    }

    /** Contar por hora de chegada desenha um gráfico que não aconteceu. */
    static void scenario1_eventVsProcessingTime() {
        title("Cenário 1 — Tempo do evento × tempo de processamento (cliques por minuto, 30% dos usuários num túnel das 4:00 às 6:00)");
        List<Event> events = Workload.generate(ANALYZED, true, 1);
        long[] byEvent = new long[10], byArrival = new long[12];
        for (Event e : events) {
            byEvent[(int) (e.eventTime() / MIN)]++;
            int a = (int) (e.arrivalTime() / MIN);
            if (a < byArrival.length) byArrival[a]++;
        }
        System.out.printf("  %-8s %18s %22s %10s%n", "minuto", "pelo tempo do evento", "pela hora de chegada", "erro");
        long totalErr = 0;
        for (int m = 0; m < 10; m++) {
            long err = byArrival[m] - byEvent[m];
            totalErr += Math.abs(err);
            System.out.printf("  %d:00    %18s %22s %+10d%s%n", m, fmt(byEvent[m]), fmt(byArrival[m]), err,
                    Math.abs(err) > 0.2 * byEvent[m] ? "  ←" : "");
        }
        System.out.printf("  depois das 10:00 ainda chegam %s cliques que aconteceram antes das 10:00%n", fmt(events.stream().filter(e -> e.arrivalTime() >= ANALYZED).count()));
        System.out.printf("  soma dos erros por minuto: %s de %s cliques%n", fmt(totalErr), fmt(events.size()));
        System.out.println("  » Pela hora de chegada, o app \"caiu\" das 4:00 às 6:00 e teve um pico às 6:00. Nada disso aconteceu: foi o túnel.");
        System.out.println("  » Quem pergunta \"quantos cliques houve às 4h?\" quer o tempo do evento. O custo é ter de esperar quem está atrasado.");
    }

    /** Quanto os eventos chegam fora de ordem. */
    static void scenario2_disorder() {
        title("Cenário 2 — Fora de ordem: o atraso em relação ao maior tempo já visto (10 min, sem túnel)");
        List<Event> events = Workload.generate(ANALYZED, false, 2);
        long maxSeen = Long.MIN_VALUE;
        List<Long> behind = new ArrayList<>();
        long outOfOrder = 0;
        for (Event e : events) {
            if (e.eventTime() < maxSeen) {
                outOfOrder++;
                behind.add(maxSeen - e.eventTime());
            }
            maxSeen = Math.max(maxSeen, e.eventTime());
        }
        long[] b = behind.stream().mapToLong(Long::longValue).sorted().toArray();
        System.out.printf("  %s eventos, %s (%.1f%%) chegaram depois de um evento mais novo%n", fmt(events.size()), fmt(outOfOrder), 100.0 * outOfOrder / events.size());
        System.out.printf("  quanto atrás do mais novo já visto: p50 %s · p90 %s · p99 %s · máx %s%n", dur(pct(b, 50)), dur(pct(b, 90)), dur(pct(b, 99)), dur(b[b.length - 1]));
        System.out.println("  » A maioria está só um pouco fora de ordem (rede). A cauda (celular offline) chega minutos depois.");
        System.out.println("  » Não existe um atraso que pegue todos: é uma escolha entre esperar e descartar.");
    }

    /** Fixas, deslizantes e de sessão sobre os mesmos cliques. */
    static void scenario3_windowTypes() {
        title("Cenário 3 — Tipos de janela sobre os mesmos cliques (10 min, todos os eventos, sem descarte)");
        List<Event> events = Workload.generate(ANALYZED, false, 3);
        WindowOperator tumbling = new WindowOperator(MIN, MIN, 0, Long.MAX_VALUE / 4);
        WindowOperator sliding = new WindowOperator(MIN, 10_000, 0, Long.MAX_VALUE / 4);
        SessionWindows sessions = new SessionWindows(15_000);
        for (Event e : events) {
            tumbling.process(e);
            sliding.process(e);
            sessions.process(e);
        }
        tumbling.finish(Long.MAX_VALUE / 4);
        sliding.finish(Long.MAX_VALUE / 4);
        Map<Long, Long> t = tumbling.finalCounts(), s = sliding.finalCounts();
        long tumblingWins = t.keySet().stream().filter(k -> k >= 0 && k < ANALYZED).count();
        long slidingWins = s.keySet().stream().filter(k -> k >= 0 && k + MIN <= ANALYZED).count();
        System.out.printf("  fixas de 1 min: %d janelas, cada clique em 1 · ex.: [3:00, 4:00) = %s%n", tumblingWins, fmt(t.get(3 * MIN)));
        System.out.printf("  deslizantes de 1 min a cada 10 s: %d janelas completas, cada clique em 6 · ex.: [3:20, 4:20) = %s%n", slidingWins, fmt(s.get(200_000L)));
        System.out.printf("  sessões (15 s sem clique encerra): %s sessões de %d usuários, %.1f cliques por sessão em média%n",
                fmt(sessions.totalSessions()), Workload.USERS, (double) events.size() / sessions.totalSessions());
        List<SessionWindows.Session> u7 = sessions.sessions("u7");
        System.out.printf("  sessões do u7: %d · as 3 primeiras: %s%n", u7.size(),
                u7.stream().limit(3).map(x -> "[" + clock(x.start()) + "–" + clock(x.end()) + ", " + x.events() + " cliques]").toList());
        System.out.printf("  %s vezes um clique atrasado caiu no buraco entre duas sessões já abertas e as juntou numa só%n", fmt(sessions.merges));
        System.out.println("  » Fixas: relatórios por período. Deslizantes: \"média dos últimos 5 min\", atualizada com frequência.");
        System.out.println("  » Sessão: o tamanho depende dos dados, e um evento atrasado pode fundir duas sessões que pareciam encerradas.");
    }

    /** O watermark decide quando a janela fecha: cedo = rápido e incompleto; tarde = completo e lento. */
    static void scenario4_watermarkTradeoff() {
        title("Cenário 4 — Watermark: atraso permitido × completude × latência (janelas fixas de 1 min, 10 min)");
        List<Event> events = Workload.generate(20 * MIN, false, 4);
        Map<Long, Long> truth = truth(events, MIN, MIN);
        System.out.printf("  %-18s %18s %20s %18s %16s%n", "atraso permitido", "eventos descartados", "janelas exatas (de 10)", "latência média", "latência máx.");
        for (long d : new long[]{0, 500, 2_000, 10_000, 60_000, 300_000}) {
            WindowOperator op = new WindowOperator(MIN, MIN, d, 0);
            op.analyzedUntil = ANALYZED;
            events.forEach(op::process);
            op.finish(events.get(events.size() - 1).arrivalTime());
            long exact = 0;
            long latSum = 0, latMax = 0;
            for (WindowOperator.Result r : op.results) {
                if (r.start() >= ANALYZED || r.update()) continue;
                if (r.count() == truth.get(r.start())) exact++;
                long lat = r.emittedAt() - r.end();
                latSum += lat;
                latMax = Math.max(latMax, lat);
            }
            long droppedInRange = op.droppedAnalyzed;
            long inRange = events.stream().filter(e -> e.eventTime() < ANALYZED).count();
            System.out.printf("  %-18s %11s (%5.2f%%) %20d %18s %16s%n", d == 0 ? "0 (nenhum)" : dur(d), fmt(droppedInRange), 100.0 * droppedInRange / inRange,
                    exact, dur(latSum / 10), dur(latMax));
        }
        System.out.println("  latência = do fim da janela (tempo do evento) até o resultado sair (tempo de processamento)");
        System.out.println("  » Esperar 2 s já pega quase todos os atrasos de rede. Os celulares offline só entram esperando minutos.");
        System.out.println("  » Nenhum atraso fixo deixa todas as janelas exatas sem segurar o resultado por 5 min.");
    }

    /** Emitir cedo e corrigir depois: resultado rápido e, no fim, exato. */
    static void scenario5_allowedLateness() {
        title("Cenário 5 — Allowed lateness: emitir com watermark de 2 s e aceitar atualizações depois");
        List<Event> events = Workload.generate(20 * MIN, false, 4);
        Map<Long, Long> truth = truth(events, MIN, MIN);
        System.out.printf("  %-20s %14s %16s %22s %20s%n", "aceita atrasos por", "descartados", "atualizações", "janelas exatas no fim", "janelas guardadas (pico)");
        for (long l : new long[]{0, MIN, 5 * MIN}) {
            WindowOperator op = new WindowOperator(MIN, MIN, 2_000, l);
            op.analyzedUntil = ANALYZED;
            events.forEach(op::process);
            op.finish(events.get(events.size() - 1).arrivalTime());
            Map<Long, Long> fin = op.finalCounts();
            long exact = 0, updates = 0;
            for (long m = 0; m < 10; m++) if (fin.get(m * MIN).equals(truth.get(m * MIN))) exact++;
            for (WindowOperator.Result r : op.results) if (r.update() && r.start() < ANALYZED) updates++;
            System.out.printf("  %-20s %14s %16s %22d %20d%n", l == 0 ? "0" : dur(l), fmt(op.droppedAnalyzed), fmt(updates), exact, op.peakOpenWindows);
        }
        WindowOperator op = new WindowOperator(MIN, MIN, 2_000, 5 * MIN);
        events.forEach(op::process);
        System.out.println("  a janela [3:00, 4:00) vista pelo sink:");
        List<WindowOperator.Result> w3 = op.results.stream().filter(r -> r.start() == 3 * MIN).toList();
        for (int i = 0; i < w3.size(); i++) {
            WindowOperator.Result r = w3.get(i);
            if (i < 3 || i == w3.size() - 1) System.out.printf("    %-11s emitido às %s: %s%n", r.update() ? "atualização" : "primeiro", clock(r.emittedAt()), fmt(r.count()));
            else if (i == 3) System.out.printf("    … mais %d atualizações …%n", w3.size() - 4);
        }
        System.out.printf("    valor real: %s%n", fmt(truth.get(3 * MIN)));
        System.out.println("  » O primeiro resultado sai 2 s depois do fim da janela; os atrasados chegam como correções (upsert por janela).");
        System.out.println("  » O preço: guardar estado de cada janela pelo tempo aceito e um sink que aceite sobrescrever.");
    }

    /** Guardar um contador por janela, não a lista de eventos; e janelas deslizantes por fatias. */
    static void scenario6_incrementalState() {
        title("Cenário 6 — Estado: agregação incremental e fatias (10 min, 30 mil cliques)");
        List<Event> events = Workload.generate(ANALYZED, false, 6);
        WindowOperator tumbling = new WindowOperator(MIN, MIN, 2_000, 0);
        WindowOperator slidingNaive = new WindowOperator(MIN, 1_000, 2_000, 0);
        WindowOperator panes = new WindowOperator(1_000, 1_000, 2_000, MIN - 1_000);   // a fatia vive até a última janela que a contém
        for (Event e : events) {
            tumbling.process(e);
            slidingNaive.process(e);
            panes.process(e);
        }
        long bufferedPeak = peakBuffered(events, MIN, 2_000);
        System.out.printf("  fixas de 1 min, guardando a lista de eventos: até %s eventos na memória (~%s)%n", fmt(bufferedPeak), kb(bufferedPeak * 48));
        System.out.printf("  fixas de 1 min, guardando só um contador: até %d janelas abertas (%d bytes), %.1f atualização por evento%n",
                tumbling.peakOpenWindows, tumbling.peakOpenWindows * 16, (double) tumbling.stateUpdates / events.size());
        System.out.printf("  deslizantes de 1 min a cada 1 s, contador por janela: %.1f atualizações por evento, até %d janelas abertas%n",
                (double) slidingNaive.stateUpdates / events.size(), slidingNaive.peakOpenWindows);
        System.out.printf("  deslizantes por fatias de 1 s (soma 60 fatias ao emitir): %.1f atualização por evento + 60 somas por janela emitida%n",
                (double) panes.stateUpdates / events.size());
        System.out.println("  » Contagem, soma, mínimo, média (soma + contagem) e sketches como HyperLogLog (exemplo 23) agregam incrementalmente.");
        System.out.println("  » Mediana exata não: precisa guardar os valores. Use um sketch de quantis (t-digest) ou aceite o custo.");
    }

    /** Crash no meio: estado e posição no log precisam ser salvos juntos. */
    static void scenario7_checkpoints() {
        title("Cenário 7 — Crash depois de 14.500 eventos, checkpoint a cada 5.000: o que acontece com as contagens");
        List<Event> events = Workload.generate(15 * MIN, false, 7);
        WindowOperator ref = run(events, 0, events.size(), null);
        Map<Long, Long> expected = ref.finalCounts();
        int crashAt = 14_500, every = 5_000, lastCkpt = crashAt / every * every;
        System.out.printf("  %-46s %16s %18s %20s%n", "recuperação", "janelas erradas", "eventos reprocessados", "resultados repetidos no sink");

        // A: posição no log salva a cada 5.000, estado só em memória
        WindowOperator a1 = run(events, 0, crashAt, null);
        WindowOperator a2 = run(events, lastCkpt, events.size(), null);
        report("A. só a posição salva (estado perdido)", merge(a1, a2), expected, crashAt - lastCkpt, dupes(a1, a2, lastCkpt));

        // B: sem nada salvo, reprocessa desde o começo do log
        WindowOperator b2 = run(events, 0, events.size(), null);
        report("B. nada salvo, relê o log do começo", merge(a1, b2), expected, crashAt, dupes(a1, b2, 0));

        // C: checkpoint de (estado, watermark, posição) juntos a cada 5.000
        WindowOperator.Snapshot[] ckpt = new WindowOperator.Snapshot[1];
        WindowOperator c1 = run(events, 0, crashAt, s -> { if (s.offset % every == 0) ckpt[0] = s.snapshot(); });
        WindowOperator c2 = new WindowOperator(MIN, MIN, 2_000, 0);
        c2.restore(ckpt[0]);
        for (int i = ckpt[0].offset(); i < events.size(); i++) c2.process(events.get(i));
        c2.finish(events.get(events.size() - 1).arrivalTime());
        int repeated = dupes(c1, c2, ckpt[0].offset());
        report("C. checkpoint de estado + posição", merge(c1, c2), expected, crashAt - ckpt[0].offset(), repeated);
        System.out.printf("  %-46s %16s %18s %20s%n", "D. C + sink que sobrescreve (upsert)", "0 de " + expected.size(), fmt(crashAt - ckpt[0].offset()), "1, sem efeito");
        System.out.println("  » A: relê o log a partir da posição salva, mas com o estado vazio: a janela que estava aberta naquela posição perde o que tinha contado antes dela.");
        System.out.printf("  » C: estado e posição do mesmo instante; repetir os %s eventos depois do checkpoint dá exatamente o mesmo estado.%n", fmt(crashAt - ckpt[0].offset()));
        System.out.println("  » As emissões repetidas exigem um sink idempotente (upsert) ou transacional, que só publica no checkpoint (exemplos 14 e 20).");
    }

    // ---------- helpers ----------

    interface Hook {
        void after(WindowOperator op);
    }

    static WindowOperator run(List<Event> events, int from, int to, Hook hook) {
        WindowOperator op = new WindowOperator(MIN, MIN, 2_000, 0);
        op.offset = from;
        for (int i = from; i < to; i++) {
            op.process(events.get(i));
            if (hook != null) hook.after(op);
        }
        if (to == events.size()) op.finish(events.get(events.size() - 1).arrivalTime());
        return op;
    }

    /** O que o sink fica valendo: resultados da primeira execução até o crash, depois os da recuperação (último vence). */
    static Map<Long, Long> merge(WindowOperator before, WindowOperator after) {
        Map<Long, Long> out = new TreeMap<>(before.finalCounts());
        out.putAll(after.finalCounts());
        return out;
    }

    /** Resultados emitidos de novo pela recuperação para janelas que já tinham sido emitidas antes do crash. */
    static int dupes(WindowOperator before, WindowOperator after, int resumedFrom) {
        Set<Long> emitted = new HashSet<>();
        for (WindowOperator.Result r : before.results) emitted.add(r.start());
        int n = 0;
        for (WindowOperator.Result r : after.results) if (emitted.contains(r.start())) n++;
        return n;
    }

    static void report(String label, Map<Long, Long> got, Map<Long, Long> expected, int reprocessed, int repeated) {
        long wrong = expected.entrySet().stream().filter(e -> !e.getValue().equals(got.get(e.getKey()))).count();
        System.out.printf("  %-46s %16s %18s %20s%n", label, wrong + " de " + expected.size(), fmt(reprocessed), fmt(repeated));
    }

    static Map<Long, Long> truth(List<Event> events, long size, long slide) {
        Map<Long, Long> t = new HashMap<>();
        for (Event e : events) t.merge(Math.floorDiv(e.eventTime(), slide) * slide, 1L, Long::sum);
        return t;
    }

    /** Pico de eventos guardados se cada janela guardasse a lista de eventos até ser emitida. */
    static long peakBuffered(List<Event> events, long size, long d) {
        TreeMap<Long, Long> open = new TreeMap<>();
        long maxSeen = Long.MIN_VALUE, wm = Long.MIN_VALUE, buffered = 0, peak = 0;
        for (Event e : events) {
            long start = Math.floorDiv(e.eventTime(), size) * size;
            if (start + size > wm) {
                open.merge(start, 1L, Long::sum);
                buffered++;
            }
            maxSeen = Math.max(maxSeen, e.eventTime());
            wm = Math.max(wm, maxSeen - d);
            while (!open.isEmpty() && open.firstKey() + size <= wm) buffered -= open.pollFirstEntry().getValue();
            peak = Math.max(peak, buffered);
        }
        return peak;
    }

    static long pct(long[] sorted, int p) {
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(p / 100.0 * sorted.length) - 1)];
    }

    static String dur(long ms) {
        if (ms < 1_000) return ms + " ms";
        if (ms < 60_000) return String.format("%.1f s", ms / 1000.0);
        return String.format("%.1f min", ms / 60_000.0);
    }

    static String clock(long ms) {
        long s = ms / 1000;
        return String.format("%d:%02d", s / 60, s % 60);
    }

    static String kb(long bytes) {
        return String.format("%.0f KB", bytes / 1024.0);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
