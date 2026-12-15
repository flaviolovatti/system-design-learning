package systemdesign.messaging.pubsub;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Ordenação por chave dentro de uma assinatura com vários workers.
 * Sem chave: qualquer worker pega a próxima — eventos do mesmo pedido terminam fora de ordem.
 * Com chave de ordenação: no máximo uma mensagem da chave em voo; a próxima só sai depois do ack.
 */
public final class Ordering {

    public record Result(String label, int messages, int keys, int keysOutOfOrder, long drainMs) {
    }

    record Ev(String key, int seq) {
    }

    /**
     * Eventos de pedidos: keys chaves com perKey eventos cada, publicados em rajadas de 2 pedidos intercalados
     * (criado A, criado B, pago A, pago B, ...). Com hotExtra > 0, pedido-0 vira chave quente:
     * perKey + hotExtra eventos espalhados uniformemente no fluxo.
     */
    public static List<Ev> events(int keys, int perKey, int hotExtra) {
        int first = hotExtra > 0 ? 1 : 0;
        List<Ev> base = new ArrayList<>();
        for (int b0 = first; b0 < keys; b0 += 2)
            for (int s = 1; s <= perKey; s++)
                for (int k = b0; k < Math.min(keys, b0 + 2); k++) base.add(new Ev("pedido-" + k, s));
        if (hotExtra == 0) return base;
        int hot = perKey + hotExtra, total = base.size() + hot, i = 0, h = 0;
        List<Ev> out = new ArrayList<>();
        for (int pos = 0; pos < total; pos++) {
            if (h < hot && (long) pos * hot >= (long) h * total) out.add(new Ev("pedido-0", ++h));
            else out.add(base.get(i++));
        }
        return out;
    }

    public static Result run(String label, List<Ev> evs, int workers, boolean orderingKey, long seed) {
        Random rnd = new Random(seed);
        int n = evs.size();
        long[] service = new long[n];
        for (int i = 0; i < n; i++) service[i] = 5 + rnd.nextInt(46);   // 5–50 ms
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < n; i++) queue.add(i);
        Set<String> inFlight = new HashSet<>();
        int[] holding = new int[workers];
        long[] finishAt = new long[workers];
        java.util.Arrays.fill(holding, -1);
        Map<String, Integer> lastApplied = new HashMap<>();
        Set<String> broken = new HashSet<>();
        int done = 0;
        long now = 0;
        while (done < n) {
            for (int w = 0; w < workers; w++) {
                int id = holding[w];
                if (id < 0 || now < finishAt[w]) continue;
                Ev e = evs.get(id);
                if (lastApplied.getOrDefault(e.key(), 0) > e.seq()) broken.add(e.key());
                lastApplied.merge(e.key(), e.seq(), Math::max);
                inFlight.remove(e.key());
                holding[w] = -1;
                done++;
            }
            for (int w = 0; w < workers; w++) {
                if (holding[w] >= 0 || queue.isEmpty()) continue;
                Integer pick = null;
                if (!orderingKey) {
                    pick = queue.pollFirst();
                } else {
                    // primeira mensagem da fila cuja chave não tem nada em voo
                    Set<String> blocked = new HashSet<>(inFlight);
                    for (var it = queue.iterator(); it.hasNext(); ) {
                        int id = it.next();
                        String k = evs.get(id).key();
                        if (!blocked.contains(k)) { pick = id; it.remove(); break; }
                        blocked.add(k);  // a fila preserva a ordem da chave: não pule eventos dela
                    }
                }
                if (pick == null) break;
                holding[w] = pick;
                finishAt[w] = now + service[pick];
                inFlight.add(evs.get(pick).key());
            }
            now++;
        }
        Set<String> keys = new HashSet<>();
        for (Ev e : evs) keys.add(e.key());
        return new Result(label, n, keys.size(), broken.size(), now);
    }
}
