package systemdesign.messaging.schemaregistry;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Upcasting para event store: eventos antigos ficam como foram gravados e, na leitura, passam por uma
 * cadeia vN → vN+1 até a versão atual. Serve para mudanças que a resolução de esquema não cobre
 * (mudança de unidade, de significado, divisão de campo).
 */
public class Upcaster {

    public record Event(int version, Map<String, Object> data) { }

    private final Map<Integer, UnaryOperator<Map<String, Object>>> steps = new LinkedHashMap<>();
    final int current;
    public long applied;

    public Upcaster(int current) { this.current = current; }

    public Upcaster step(int from, UnaryOperator<Map<String, Object>> f) {
        steps.put(from, f);
        return this;
    }

    public Event upcast(Event e) {
        Map<String, Object> d = e.data();
        for (int v = e.version(); v < current; v++) {
            d = steps.get(v).apply(new LinkedHashMap<>(d));
            applied++;
        }
        return new Event(current, d);
    }
}
