package systemdesign.dataprocessing.streaming;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Operador de janelas por tempo do evento, com watermark e allowed lateness (contagem por janela).
 *
 * WATERMARK: a afirmação "não devem mais chegar eventos com tempo menor que W". Aqui é o heurístico
 * mais comum (bounded out-of-orderness do Flink): W = maior tempo de evento visto − {@code maxDelayMs}.
 * Uma janela [início, fim) é emitida quando W ≥ fim. Atraso maior = mais eventos atrasados cabem,
 * mas o resultado sai mais tarde.
 *
 * ALLOWED LATENESS: depois de emitir, a janela fica guardada mais {@code allowedLatenessMs}. Um evento
 * atrasado que ainda cabe gera uma ATUALIZAÇÃO do resultado; depois disso, é descartado.
 *
 * Agregação INCREMENTAL: o estado de cada janela é só um contador, não a lista de eventos.
 */
final class WindowOperator {

    /** Resultado emitido para baixo: o primeiro de cada janela e as atualizações depois dele. */
    record Result(long start, long end, long count, long emittedAt, boolean update) {
    }

    /** Estado salvo num checkpoint: contadores abertos, o que já foi emitido, o watermark e a posição no log. */
    record Snapshot(TreeMap<Long, long[]> windows, long maxEventTime, long watermark, int offset, long dropped) {
    }

    private final long size, slide, maxDelayMs, allowedLatenessMs;
    private final TreeMap<Long, long[]> windows = new TreeMap<>();   // início → {contagem, já emitida (0/1)}
    final List<Result> results = new ArrayList<>();
    private long maxEventTime = Long.MIN_VALUE;
    private long watermark = Long.MIN_VALUE;
    long dropped, stateUpdates, peakOpenWindows;
    /** Para a demo: conta à parte os descartados com tempo de evento antes deste limite (o período analisado). */
    long analyzedUntil = Long.MAX_VALUE, droppedAnalyzed;
    int offset;                                                       // quantos eventos do log já processou

    /** Janelas fixas (tumbling) quando slide == size; deslizantes (hopping) quando slide &lt; size. */
    WindowOperator(long size, long slide, long maxDelayMs, long allowedLatenessMs) {
        this.size = size;
        this.slide = slide;
        this.maxDelayMs = maxDelayMs;
        this.allowedLatenessMs = allowedLatenessMs;
    }

    void process(Event e) {
        offset++;
        long last = Math.floorDiv(e.eventTime(), slide) * slide;     // a janela mais recente que contém o evento
        boolean late = false;
        for (long start = last; start > e.eventTime() - size; start -= slide) {
            if (start + size + allowedLatenessMs <= watermark) {      // janela já descartada: evento atrasado demais
                late = true;
                continue;
            }
            long[] w = windows.computeIfAbsent(start, s -> new long[2]);
            w[0]++;
            stateUpdates++;
            if (w[1] == 1) results.add(new Result(start, start + size, w[0], e.arrivalTime(), true));   // atualização
        }
        if (late) {
            dropped++;
            if (e.eventTime() < analyzedUntil) droppedAnalyzed++;
        }
        maxEventTime = Math.max(maxEventTime, e.eventTime());
        advanceWatermark(maxEventTime - maxDelayMs, e.arrivalTime());
        peakOpenWindows = Math.max(peakOpenWindows, windows.size());
    }

    /** Fim da entrada (ou um watermark de "nada mais vai chegar"): emite tudo que estiver aberto. */
    void finish(long now) {
        advanceWatermark(Long.MAX_VALUE / 2, now);
    }

    private void advanceWatermark(long candidate, long now) {
        if (candidate <= watermark) return;                           // watermark nunca volta
        watermark = candidate;
        for (Map.Entry<Long, long[]> en : windows.entrySet()) {
            long start = en.getKey();
            if (start + size > watermark) break;
            long[] w = en.getValue();
            if (w[1] == 0) {
                w[1] = 1;
                results.add(new Result(start, start + size, w[0], now, false));
            }
        }
        windows.headMap(watermark - size - allowedLatenessMs, true).clear();   // purga o que não aceita mais atrasos
    }

    long watermark() {
        return watermark;
    }

    int openWindows() {
        return windows.size();
    }

    Snapshot snapshot() {
        TreeMap<Long, long[]> copy = new TreeMap<>();
        windows.forEach((k, v) -> copy.put(k, v.clone()));
        return new Snapshot(copy, maxEventTime, watermark, offset, dropped);
    }

    void restore(Snapshot s) {
        windows.clear();
        s.windows().forEach((k, v) -> windows.put(k, v.clone()));
        maxEventTime = s.maxEventTime();
        watermark = s.watermark();
        offset = s.offset();
        dropped = s.dropped();
    }

    /** O valor final de cada janela, como o sink veria aplicando o último resultado de cada uma (upsert). */
    Map<Long, Long> finalCounts() {
        Map<Long, Long> out = new TreeMap<>();
        for (Result r : results) out.put(r.start(), r.count());
        return out;
    }
}
