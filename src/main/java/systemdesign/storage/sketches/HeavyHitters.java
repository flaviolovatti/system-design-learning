package systemdesign.storage.sketches;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Top-k (heavy hitters) num fluxo: um Count-Min Sketch conta todo mundo, e um conjunto pequeno de k
 * candidatos guarda só os mais frequentes até agora.
 *
 * A cada evento: soma no sketch, pergunta a estimativa e, se ela passa do menor candidato, o elemento
 * entra no lugar dele. Memória: o sketch (fixo) + k entradas, não importa quantos elementos distintos
 * passem. É assim que se calcula "trending topics" sem guardar um contador por hashtag.
 */
public class HeavyHitters {

    private final int k;
    private final CountMinSketch sketch;
    private final Map<String, Long> top = new HashMap<>();

    public HeavyHitters(int k, CountMinSketch sketch) {
        this.k = k;
        this.sketch = sketch;
    }

    public void offer(String key) {
        sketch.add(key, 1);
        long est = sketch.estimate(key);
        if (top.containsKey(key) || top.size() < k) {
            top.put(key, est);
            return;
        }
        String minKey = null;
        long min = Long.MAX_VALUE;
        for (Map.Entry<String, Long> e : top.entrySet()) {        // k é pequeno: varrer é barato
            if (e.getValue() < min) { min = e.getValue(); minKey = e.getKey(); }
        }
        if (est > min) {
            top.remove(minKey);
            top.put(key, est);
        }
    }

    /** Os k candidatos, do mais frequente para o menos. */
    public List<Map.Entry<String, Long>> top() {
        List<Map.Entry<String, Long>> out = new ArrayList<>(top.entrySet());
        out.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        return out;
    }
}
