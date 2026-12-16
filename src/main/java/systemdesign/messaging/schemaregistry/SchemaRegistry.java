package systemdesign.messaging.schemaregistry;

import systemdesign.messaging.schemaregistry.Compatibility.Mode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Registro em memória: subjects com versões, ids globais (o mesmo esquema em subjects diferentes
 * recebe o mesmo id) e modo de compatibilidade por subject. Conta as chamadas recebidas.
 */
public class SchemaRegistry {

    /** {@code existing}: já estava neste subject; {@code reusedId}: o id veio de outro subject com o mesmo esquema. */
    public record Result(boolean ok, int id, int version, boolean existing, boolean reusedId, List<String> problems) { }

    private final Map<Integer, Schema> byId = new LinkedHashMap<>();
    private final Map<String, Integer> idByCanonical = new LinkedHashMap<>();
    final Map<String, List<Integer>> subjects = new LinkedHashMap<>();
    private final Map<String, Mode> modes = new LinkedHashMap<>();
    Mode defaultMode = Mode.BACKWARD;   // padrão do Confluent Schema Registry
    private int nextId = 1;
    public long calls;
    public boolean down;

    public void setMode(String subject, Mode m) { modes.put(subject, m); }

    public Mode mode(String subject) { return modes.getOrDefault(subject, defaultMode); }

    private void call() {
        calls++;
        if (down) throw new IllegalStateException("registro indisponível");
    }

    public Result register(String subject, Schema s) {
        call();
        List<Integer> versions = subjects.computeIfAbsent(subject, k -> new ArrayList<>());
        Integer existingId = idByCanonical.get(s.canonical());
        if (existingId != null && versions.contains(existingId))
            return new Result(true, existingId, versions.indexOf(existingId) + 1, true, false, List.of());
        List<Schema> prev = versions.stream().map(byId::get).toList();
        List<String> problems = Compatibility.check(mode(subject), s, prev);
        if (!problems.isEmpty()) return new Result(false, -1, -1, false, false, problems);
        int id = existingId != null ? existingId : nextId++;
        byId.putIfAbsent(id, s);
        idByCanonical.putIfAbsent(s.canonical(), id);
        versions.add(id);
        return new Result(true, id, versions.size(), false, existingId != null, List.of());
    }

    /** Produtor com auto-registro desligado: só pergunta qual id o esquema já tem no subject. */
    public Integer lookup(String subject, Schema s) {
        call();
        Integer id = idByCanonical.get(s.canonical());
        return id != null && subjects.getOrDefault(subject, List.of()).contains(id) ? id : null;
    }

    public Schema byId(int id) {
        call();
        Schema s = byId.get(id);
        if (s == null) throw new IllegalArgumentException("id desconhecido " + id);
        return s;
    }

    public List<Integer> versions(String subject) { return subjects.getOrDefault(subject, List.of()); }
}
