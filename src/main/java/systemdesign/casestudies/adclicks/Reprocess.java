package systemdesign.casestudies.adclicks;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lambda × kappa (exemplos 38 e 43) e reconciliação stream × batch (exemplo 41).
 *
 * Bug: a versão do agregador em produção conta duas vezes os cliques do app v2 (um campo duplicado no evento).
 *  - lambda: o batch noturno tem código próprio (sem o bug) e corrige o dia; mas são dois códigos para manter;
 *  - kappa: corrige-se o código único e relê-se o log retido do dia inteiro.
 */
final class Reprocess {

    record Diff(long keys, long keysOff, long totalStream, long totalBatch) {
    }

    private Reprocess() {
    }

    static Map<Long, Long> aggregate(List<Click> events, boolean buggy) {
        Map<Long, Long> m = new HashMap<>();
        for (Click c : events) m.merge(ExactlyOnce.key(c), buggy && c.appV2() ? 2L : 1L, Long::sum);
        return m;
    }

    /** Chaves cuja contagem do stream difere da do batch em mais de {@code tolerance} (fração). */
    static Diff reconcile(Map<Long, Long> stream, Map<Long, Long> batch, double tolerance) {
        long off = 0, ts = 0, tb = 0;
        for (Map.Entry<Long, Long> e : batch.entrySet()) {
            long s = stream.getOrDefault(e.getKey(), 0L);
            tb += e.getValue();
            if (Math.abs(s - e.getValue()) > tolerance * e.getValue()) off++;
        }
        for (long v : stream.values()) ts += v;
        return new Diff(batch.size(), off, ts, tb);
    }

    /** Agregado do stream com watermark: cliques que chegam depois de a janela fechar ficam de fora. */
    static Map<Long, Long> streamWithWatermark(List<Click> arrivalOrder, long latenessMs) {
        Map<Long, Long> m = new HashMap<>();
        long maxEvent = Long.MIN_VALUE;
        for (Click c : arrivalOrder) {
            maxEvent = Math.max(maxEvent, c.eventMs());
            long watermark = maxEvent - latenessMs;
            if ((c.minute() + 1) * 60_000 <= watermark) continue;   // janela já fechou
            m.merge(ExactlyOnce.key(c), 1L, Long::sum);
        }
        return m;
    }
}
