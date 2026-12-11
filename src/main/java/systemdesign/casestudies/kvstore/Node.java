package systemdesign.casestudies.kvstore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Um nó de armazenamento. Guarda, para cada chave, as versões que nenhuma outra domina (irmãs).
 * Também guarda HINTS: escritas que aceitou no lugar de outro nó (sloppy quorum) e devolve quando ele volta.
 */
final class Node {

    record Hint(String key, Versioned v) {
    }

    final String id;
    boolean up = true;
    final Map<String, List<Versioned>> store = new HashMap<>();
    final Map<String, List<Hint>> hints = new HashMap<>();   // nó dono → escritas guardadas para ele

    Node(String id) {
        this.id = id;
    }

    /** Aplica uma versão: descarta as que ela domina; se ela já é dominada, ignora. Devolve true se mudou algo. */
    boolean apply(String key, Versioned v) {
        List<Versioned> cur = store.computeIfAbsent(key, k -> new ArrayList<>());
        for (Versioned c : cur) {
            if (c.sameEvent(v) || c.descends(v)) return false;     // já tem esta versão ou uma mais nova
        }
        cur.removeIf(v::descends);                                  // some o que a nova já tinha visto
        cur.add(v);
        return true;
    }

    List<Versioned> read(String key) {
        return store.getOrDefault(key, List.of());
    }

    void hint(String owner, String key, Versioned v) {
        hints.computeIfAbsent(owner, k -> new ArrayList<>()).add(new Hint(key, v));
    }

    int hintCount() {
        return hints.values().stream().mapToInt(List::size).sum();
    }
}
