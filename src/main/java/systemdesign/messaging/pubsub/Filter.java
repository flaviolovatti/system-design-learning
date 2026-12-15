package systemdesign.messaging.pubsub;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Filtro de assinatura: conjunção de igualdades sobre atributos (tipo = "pedido" AND regiao = "sul").
 * Filtro vazio aceita tudo.
 */
public record Filter(Map<String, String> equals) {

    public static final Filter ALL = new Filter(Map.of());

    public static Filter of(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return new Filter(m);
    }

    public boolean matches(Map<String, String> attrs) {
        for (var e : equals.entrySet()) {
            if (!e.getValue().equals(attrs.get(e.getKey()))) return false;
        }
        return true;
    }

    /**
     * Índice de filtros: cada assinatura é indexada por UM predicado âncora ("tipo=pedido").
     * Na publicação, só as assinaturas cujas âncoras batem com algum atributo da mensagem
     * são avaliadas por completo; as demais nem são olhadas.
     */
    public static final class Index {
        private final Map<String, List<Integer>> byAnchor = new HashMap<>();
        private final List<Integer> noFilter = new ArrayList<>();
        private final List<Filter> filters = new ArrayList<>();
        public long evaluations;

        public int add(Filter f) {
            int id = filters.size();
            filters.add(f);
            if (f.equals.isEmpty()) {
                noFilter.add(id);
            } else {
                var anchor = f.equals.entrySet().iterator().next();
                byAnchor.computeIfAbsent(anchor.getKey() + "=" + anchor.getValue(), k -> new ArrayList<>()).add(id);
            }
            return id;
        }

        /** Assinaturas que aceitam a mensagem, consultando o índice. */
        public List<Integer> match(Map<String, String> attrs) {
            List<Integer> out = new ArrayList<>(noFilter);
            for (var a : attrs.entrySet()) {
                List<Integer> cands = byAnchor.get(a.getKey() + "=" + a.getValue());
                if (cands == null) continue;
                for (int id : cands) {
                    evaluations++;
                    if (filters.get(id).matches(attrs)) out.add(id);
                }
            }
            return out;
        }

        /** Mesma resposta por varredura: avalia todos os filtros. */
        public List<Integer> scan(Map<String, String> attrs) {
            List<Integer> out = new ArrayList<>();
            for (int id = 0; id < filters.size(); id++) {
                evaluations++;
                if (filters.get(id).matches(attrs)) out.add(id);
            }
            return out;
        }
    }
}
