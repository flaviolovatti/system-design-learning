package systemdesign.casestudies.adclicks;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Janelas de 1 minuto por tempo do evento, com watermark (exemplo 37).
 *
 * watermark = maior tempo de evento já visto − {@code latenessMs}. A janela [m, m+1) fecha e emite quando o
 * watermark passa do fim dela. Um clique que chega depois disso é "atrasado":
 *  - sem correção, é descartado (cobrança a menos);
 *  - com correção ({@code correctionMs} > 0), a janela fica guardada mais esse tempo e cada atrasado gera
 *    uma atualização do agregado no banco (upsert do total).
 */
final class Windows {

    record Result(long counted, long dropped, double meanEmitDelaySec, long updates) {
    }

    private Windows() {
    }

    static Result run(List<Click> clicks, long latenessMs, long correctionMs) {
        Map<Long, Long> counts = new HashMap<>();
        Map<Long, Long> closedAt = new HashMap<>();
        long maxEvent = Long.MIN_VALUE, counted = 0, dropped = 0, updates = 0;
        double delaySum = 0;
        int emitted = 0;
        long nextToClose = 0;
        long lastWindow = Workload.SECONDS / 60 - 1;
        for (Click c : clicks) {
            if (c.duplicate() || c.bot()) continue;
            maxEvent = Math.max(maxEvent, c.eventMs());
            long watermark = maxEvent - latenessMs;
            while (nextToClose <= lastWindow && watermark >= (nextToClose + 1) * 60_000) {
                closedAt.put(nextToClose, watermark);
                delaySum += (c.arriveMs() - (nextToClose + 1) * 60_000) / 1000.0;
                emitted++;
                nextToClose++;
            }
            long w = c.minute();
            Long closed = closedAt.get(w);
            if (closed == null) {
                counts.merge(w, 1L, Long::sum);
                counted++;
            } else if (correctionMs > 0 && watermark < closed + correctionMs) {
                counts.merge(w, 1L, Long::sum);
                counted++;
                updates++;
            } else {
                dropped++;
            }
        }
        // As janelas do fim da carga não têm "minuto seguinte" para empurrar o watermark (no mundo real o tráfego
        // continua). Ficam fora da média de atraso; os cliques delas contam normalmente.
        return new Result(counted, dropped, emitted == 0 ? 0 : delaySum / emitted, updates);
    }
}
