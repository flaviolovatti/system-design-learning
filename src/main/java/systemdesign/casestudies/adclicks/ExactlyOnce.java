package systemdesign.casestudies.adclicks;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * O consumidor lê o log em lotes, agrega por (anúncio, minuto) e grava no banco de agregados.
 * Ele cai {@code crashes} vezes, sempre no meio de um lote. O que se perde ou duplica depende da ordem
 * entre "confirmar o offset" e "gravar no banco" (exemplos 14 e 37):
 *
 *  - AT_MOST_ONCE: confirma o offset e depois grava incrementos; a queda perde o resto do lote;
 *  - AT_LEAST_ONCE: grava incrementos e depois confirma; a queda faz o lote ser relido e somado de novo;
 *  - CHECKPOINT_INCREMENT: guarda estado + offset num checkpoint, mas o banco ainda recebe incrementos;
 *    o estado fica certo, o banco não (o checkpoint sozinho não basta);
 *  - CHECKPOINT_UPSERT: checkpoint + banco recebe o TOTAL da chave (upsert idempotente); regravar é inofensivo.
 */
final class ExactlyOnce {

    enum Mode { AT_MOST_ONCE, AT_LEAST_ONCE, CHECKPOINT_INCREMENT, CHECKPOINT_UPSERT }

    record Result(Mode mode, long lost, long duplicated, long sinkWrites) {
    }

    private ExactlyOnce() {
    }

    static long key(Click c) {
        return c.ad() * 1_000L + c.minute();
    }

    static Map<Long, Long> truth(List<Click> events) {
        Map<Long, Long> t = new HashMap<>();
        for (Click c : events) t.merge(key(c), 1L, Long::sum);
        return t;
    }

    /** {@code crashAt}: índices de lote em que há queda; a queda acontece depois de 60% do trabalho do lote. */
    static Result run(List<Click> events, Mode mode, int batch, int[] crashAt) {
        Map<Long, Long> sink = new HashMap<>();
        Map<Long, Long> state = new HashMap<>();
        Map<Long, Long> checkpoint = new HashMap<>();
        long writes = 0;
        int committed = 0;                       // próximo offset a ler depois de um reinício
        int nextCrash = 0, batchIndex = 0;
        int pos = 0;
        while (pos < events.size()) {
            int end = Math.min(events.size(), pos + batch);
            boolean crash = nextCrash < crashAt.length && crashAt[nextCrash] == batchIndex;
            int stopAfter = crash ? (int) ((end - pos) * 0.6) : Integer.MAX_VALUE;
            switch (mode) {
                case AT_MOST_ONCE -> {
                    committed = end;
                    for (int i = pos, n = 0; i < end && n < stopAfter; i++, n++) {
                        sink.merge(key(events.get(i)), 1L, Long::sum);
                        writes++;
                    }
                }
                case AT_LEAST_ONCE -> {
                    for (int i = pos, n = 0; i < end && n < stopAfter; i++, n++) {
                        sink.merge(key(events.get(i)), 1L, Long::sum);
                        writes++;
                    }
                    if (!crash) committed = end;
                }
                case CHECKPOINT_INCREMENT, CHECKPOINT_UPSERT -> {
                    Map<Long, Long> delta = new HashMap<>();
                    for (int i = pos; i < end; i++) {
                        long k = key(events.get(i));
                        state.merge(k, 1L, Long::sum);
                        delta.merge(k, 1L, Long::sum);
                    }
                    int n = 0;
                    int limit = crash ? (int) (delta.size() * 0.6) : Integer.MAX_VALUE;
                    for (Map.Entry<Long, Long> e : delta.entrySet()) {
                        if (n++ >= limit) break;
                        if (mode == Mode.CHECKPOINT_UPSERT) sink.put(e.getKey(), state.get(e.getKey()));
                        else sink.merge(e.getKey(), e.getValue(), Long::sum);
                        writes++;
                    }
                    if (!crash) {
                        checkpoint = new HashMap<>(state);
                        committed = end;
                    }
                }
            }
            batchIndex++;
            if (crash) {
                nextCrash++;
                state = new HashMap<>(checkpoint);      // reinício: memória perdida, volta ao último checkpoint
                pos = committed;
            } else {
                pos = end;
            }
        }
        long lost = 0, dup = 0;
        Map<Long, Long> t = truth(events);
        for (Map.Entry<Long, Long> e : t.entrySet()) {
            long got = sink.getOrDefault(e.getKey(), 0L);
            if (got < e.getValue()) lost += e.getValue() - got;
            else dup += got - e.getValue();
        }
        return new Result(mode, lost, dup, writes);
    }
}
