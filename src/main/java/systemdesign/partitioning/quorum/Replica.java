package systemdesign.partitioning.quorum;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Uma réplica: guarda a versão mais nova de cada chave e, quando está substituindo um nó
 * que caiu (sloppy quorum), guarda também "dicas" para entregar a ele quando voltar.
 */
public final class Replica {

    /** Escrita guardada em nome de outra réplica, que estava fora (hinted handoff). */
    record Hint(String target, String key, Versioned value) {}

    private final String id;
    private boolean up = true;
    private final Map<String, Versioned> data = new HashMap<>();
    private final List<Hint> hints = new ArrayList<>();

    public Replica(String id) {
        this.id = id;
    }

    /** Aplica a escrita só se for mais nova que a que já tem (LWW). */
    void write(String key, Versioned v) {
        Versioned cur = data.get(key);
        if (v.newerThan(cur)) data.put(key, v);
    }

    Versioned read(String key) {
        return data.get(key);
    }

    void addHint(Hint h) {
        hints.add(h);
    }

    List<Hint> hints() {
        return hints;
    }

    public String id() { return id; }

    public boolean isUp() { return up; }

    public void setUp(boolean up) { this.up = up; }

    @Override
    public String toString() { return id; }
}
