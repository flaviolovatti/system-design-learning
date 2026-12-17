package systemdesign.traffic.authorization;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Autorização por relações no estilo Zanzibar: tuplas {@code objeto#relação@sujeito} num store versionado
 * e regras de reescrita por tipo (this, computed_userset, tuple_to_userset, união, interseção, exclusão).
 *
 * Tudo em memória. Uma "leitura" é uma consulta ao store (uma chave objeto#relação, ou um sujeito no índice reverso):
 * é o custo que a demo conta.
 */
final class Rebac {

    // ------------------------------------------------------------------ tuplas e store versionado

    record Tuple(String object, String relation, String subject) {
        static Tuple parse(String s) {
            int h = s.indexOf('#'), at = s.indexOf('@');
            return new Tuple(s.substring(0, h), s.substring(h + 1, at), s.substring(at + 1));
        }

        @Override
        public String toString() {
            return object + "#" + relation + "@" + subject;
        }
    }

    /** Store de tuplas com versão: cada escrita ganha um timestamp de commit, e a leitura é feita num snapshot. */
    static final class Store {
        private static final class Entry {
            final Tuple t;
            final long added;
            long removed = Long.MAX_VALUE;

            Entry(Tuple t, long added) {
                this.t = t;
                this.added = added;
            }

            boolean visible(long snap) {
                return added <= snap && snap < removed;
            }
        }

        private final Map<String, List<Entry>> byKey = new LinkedHashMap<>();
        private final Map<String, List<Entry>> bySubject = new LinkedHashMap<>();
        private long clock = 0;
        long reads = 0;
        /** Leituras por chave, para achar o ponto quente (cenário 7). Só conta quando ligado. */
        Map<String, Integer> readsByKey = null;

        long now() {
            return clock;
        }

        long write(Tuple t) {
            clock++;
            Entry e = new Entry(t, clock);
            byKey.computeIfAbsent(t.object() + "#" + t.relation(), k -> new ArrayList<>()).add(e);
            bySubject.computeIfAbsent(t.subject(), k -> new ArrayList<>()).add(e);
            return clock;
        }

        long write(String s) {
            return write(Tuple.parse(s));
        }

        long delete(Tuple t) {
            clock++;
            for (Entry e : byKey.getOrDefault(t.object() + "#" + t.relation(), List.of())) {
                if (e.t.equals(t) && e.removed == Long.MAX_VALUE) e.removed = clock;
            }
            return clock;
        }

        /** Sujeitos de objeto#relação visíveis no snapshot, na ordem em que foram escritos. Uma leitura. */
        List<String> read(String object, String relation, long snap) {
            reads++;
            String k = object + "#" + relation;
            if (readsByKey != null) readsByKey.merge(k, 1, Integer::sum);
            List<String> out = new ArrayList<>();
            for (Entry e : byKey.getOrDefault(k, List.of())) if (e.visible(snap)) out.add(e.t.subject());
            return out;
        }

        /** Índice reverso: tuplas em que o sujeito aparece. Uma leitura. */
        List<Tuple> readBySubject(String subject, long snap) {
            reads++;
            List<Tuple> out = new ArrayList<>();
            for (Entry e : bySubject.getOrDefault(subject, List.of())) if (e.visible(snap)) out.add(e.t);
            return out;
        }

        int size(long snap) {
            int n = 0;
            for (List<Entry> l : byKey.values()) for (Entry e : l) if (e.visible(snap)) n++;
            return n;
        }

        List<Tuple> all(long snap) {
            List<Tuple> out = new ArrayList<>();
            for (List<Entry> l : byKey.values()) for (Entry e : l) if (e.visible(snap)) out.add(e.t);
            return out;
        }
    }

    // ------------------------------------------------------------------ regras de reescrita

    sealed interface Rw permits This, Computed, Ttu, Union, Inter, Excl {
    }

    /** Os sujeitos escritos diretamente em objeto#relação. */
    record This() implements Rw {
    }

    /** Outra relação do mesmo objeto: "todo editor é viewer". */
    record Computed(String relation) implements Rw {
    }

    /** Segue a tupla tupleset (ex.: parent) e pergunta a relação no objeto apontado: "viewer da pasta é viewer do doc". */
    record Ttu(String tupleset, String relation) implements Rw {
    }

    record Union(List<Rw> parts) implements Rw {
    }

    record Inter(List<Rw> parts) implements Rw {
    }

    record Excl(Rw base, Rw minus) implements Rw {
    }

    static final This THIS = new This();

    static Union union(Rw... p) {
        return new Union(List.of(p));
    }

    /** Esquema da demo: documentos dentro de pastas, pastas dentro de pastas, grupos aninhados e uma organização. */
    static Map<String, Map<String, Rw>> schema() {
        Map<String, Map<String, Rw>> s = new LinkedHashMap<>();
        Map<String, Rw> doc = new LinkedHashMap<>();
        doc.put("owner", THIS);
        doc.put("editor", union(THIS, new Computed("owner"), new Ttu("parent", "editor")));
        doc.put("viewer", new Excl(union(THIS, new Computed("editor"), new Ttu("parent", "viewer")), new Computed("blocked")));
        doc.put("blocked", THIS);
        doc.put("parent", THIS);
        s.put("doc", doc);
        Map<String, Rw> folder = new LinkedHashMap<>();
        folder.put("owner", THIS);
        folder.put("editor", union(THIS, new Computed("owner"), new Ttu("parent", "editor")));
        folder.put("viewer", union(THIS, new Computed("editor"), new Ttu("parent", "viewer")));
        folder.put("parent", THIS);
        s.put("folder", folder);
        s.put("group", Map.of("member", THIS));
        s.put("org", Map.of("member", THIS));
        return s;
    }

    static String type(String object) {
        return object.substring(0, object.indexOf(':'));
    }

    /** Constrói o índice Leopard: para cada usuário, o fecho transitivo dos grupos (sem contar como leituras do Check). */
    static Map<String, Set<String>> leopard(Store st, List<String> users, long snap) {
        long r0 = st.reads;
        Map<String, Set<String>> idx = new LinkedHashMap<>();
        for (String u : users) {
            Set<String> groups = new LinkedHashSet<>();
            java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>(List.of(u));
            while (!q.isEmpty()) {
                for (Tuple t : st.readBySubject(q.poll(), snap)) {
                    if (t.relation().equals("member") && groups.add(t.object())) q.add(t.object() + "#member");
                }
            }
            idx.put(u, groups);
        }
        st.reads = r0;
        return idx;
    }

    // ------------------------------------------------------------------ motor

    record Step(int depth, String what, boolean result) {
    }

    record Result(boolean allowed, long reads, int dispatches, int maxDepth, boolean depthExceeded, List<Step> trace) {
    }

    static final class Engine {
        final Store store;
        final Map<String, Map<String, Rw>> schema;
        int depthLimit = 25;
        /** Memo por requisição: a mesma subpergunta não é refeita dentro de um Check. */
        boolean memoPerRequest = false;
        /** Cache compartilhado entre requisições, por snapshot (cenário 7). null = desligado. */
        Map<String, Boolean> shared = null;
        /** Só o resultado da pergunta de topo vai para o cache compartilhado (false) ou toda subpergunta (true). */
        boolean cacheSubproblems = false;
        boolean tracing = false;
        /** Índice estilo Leopard: usuário → todos os grupos dos quais é membro, direta ou indiretamente. null = desligado. */
        Map<String, Set<String>> leopard = null;

        private long reads0;
        private int dispatches, maxDepth;
        private boolean exceeded;
        private List<Step> trace;
        private Map<String, Boolean> memo;
        long cacheHits = 0;

        Engine(Store store) {
            this.store = store;
            this.schema = schema();
        }

        Result check(String object, String relation, String user, long snap) {
            reads0 = store.reads;
            dispatches = 0;
            maxDepth = 0;
            exceeded = false;
            trace = tracing ? new ArrayList<>() : null;
            memo = memoPerRequest ? new LinkedHashMap<>() : null;
            String key = object + "#" + relation + "@" + user;
            boolean r;
            if (shared != null && shared.containsKey(key)) {
                cacheHits++;
                r = shared.get(key);
            } else {
                r = check(object, relation, user, snap, 1);
                if (shared != null) shared.put(key, r);
            }
            return new Result(r, store.reads - reads0, dispatches, maxDepth, exceeded, trace);
        }

        private boolean check(String object, String relation, String user, long snap, int depth) {
            String key = object + "#" + relation + "@" + user;
            if (depth > 1 && cacheSubproblems && shared != null && shared.containsKey(key)) {
                cacheHits++;
                return shared.get(key);
            }
            if (memo != null && memo.containsKey(key)) return memo.get(key);
            dispatches++;
            maxDepth = Math.max(maxDepth, depth);
            if (depth > depthLimit) {
                exceeded = true;
                if (trace != null) trace.add(new Step(depth, object + "#" + relation + " — limite de profundidade", false));
                return false;
            }
            if (leopard != null && relation.equals("member") && (type(object).equals("group") || type(object).equals("org"))) {
                store.reads++; // uma consulta ao índice responde a cadeia inteira de grupos
                boolean in = leopard.getOrDefault(user, Set.of()).contains(object);
                if (trace != null) trace.add(new Step(depth, object + "#member (índice)", in));
                return in;
            }
            if (memo != null) memo.put(key, false); // em andamento: um ciclo responde "não" em vez de voltar aqui
            int at = trace == null ? -1 : trace.size();
            if (trace != null) trace.add(null);
            Rw rw = schema.get(type(object)).get(relation);
            boolean r = eval(rw, object, relation, user, snap, depth);
            if (trace != null) trace.set(at, new Step(depth, object + "#" + relation, r));
            if (memo != null) memo.put(key, r);
            if (depth > 1 && cacheSubproblems && shared != null) shared.put(key, r);
            return r;
        }

        private boolean eval(Rw rw, String object, String rel, String user, long snap, int depth) {
            return switch (rw) {
                case This t -> {
                    for (String s : store.read(object, rel, snap)) {
                        if (s.equals(user)) {
                            if (trace != null) trace.add(new Step(depth + 1, "tupla " + object + "#" + rel + "@" + user, true));
                            yield true;
                        }
                        int h = s.indexOf('#');
                        if (h > 0 && check(s.substring(0, h), s.substring(h + 1), user, snap, depth + 1)) yield true;
                    }
                    yield false;
                }
                case Computed c -> check(object, c.relation(), user, snap, depth + 1);
                case Ttu t -> {
                    for (String p : store.read(object, t.tupleset(), snap)) {
                        if (check(p, t.relation(), user, snap, depth + 1)) yield true;
                    }
                    yield false;
                }
                case Union u -> {
                    for (Rw p : u.parts()) if (eval(p, object, rel, user, snap, depth)) yield true;
                    yield false;
                }
                case Inter i -> {
                    for (Rw p : i.parts()) if (!eval(p, object, rel, user, snap, depth)) yield false;
                    yield true;
                }
                case Excl e -> eval(e.base(), object, rel, user, snap, depth) && !eval(e.minus(), object, rel, user, snap, depth);
            };
        }

        // ---------------------------------------------------------- Expand

        record Node(String label, List<Node> kids) {
        }

        int expandReads;

        Node expand(String object, String relation, long snap) {
            long r0 = store.reads;
            Node n = expand(object, relation, snap, 1);
            expandReads = (int) (store.reads - r0);
            return n;
        }

        private Node expand(String object, String relation, long snap, int depth) {
            Rw rw = schema.get(type(object)).get(relation);
            Node inner = expandRw(rw, object, relation, snap, depth);
            return new Node(object + "#" + relation, List.of(inner));
        }

        private Node expandRw(Rw rw, String object, String relation, long snap, int depth) {
            return switch (rw) {
                case This t -> {
                    List<Node> kids = new ArrayList<>();
                    for (String s : store.read(object, relation, snap)) {
                        int h = s.indexOf('#');
                        kids.add(h > 0 && depth < depthLimit ? expand(s.substring(0, h), s.substring(h + 1), snap, depth + 1) : new Node(s, List.of()));
                    }
                    yield new Node("this", kids);
                }
                case Computed c -> expand(object, c.relation(), snap, depth + 1);
                case Ttu t -> {
                    List<Node> kids = new ArrayList<>();
                    for (String p : store.read(object, t.tupleset(), snap)) kids.add(expand(p, t.relation(), snap, depth + 1));
                    yield new Node(t.tupleset() + "→" + t.relation(), kids);
                }
                case Union u -> {
                    List<Node> kids = new ArrayList<>();
                    for (Rw p : u.parts()) kids.add(expandRw(p, object, relation, snap, depth));
                    yield new Node("união", kids);
                }
                case Inter i -> {
                    List<Node> kids = new ArrayList<>();
                    for (Rw p : i.parts()) kids.add(expandRw(p, object, relation, snap, depth));
                    yield new Node("interseção", kids);
                }
                case Excl e -> new Node("exclusão", List.of(expandRw(e.base(), object, relation, snap, depth), expandRw(e.minus(), object, relation, snap, depth)));
            };
        }

        /** Usuários de uma árvore de Expand (união, interseção e exclusão de conjuntos). */
        static Set<String> users(Node n) {
            Set<String> out = new LinkedHashSet<>();
            if (n.kids().isEmpty()) {
                if (n.label().startsWith("user:")) out.add(n.label());
                return out;
            }
            switch (n.label()) {
                case "interseção" -> {
                    out.addAll(users(n.kids().get(0)));
                    for (int i = 1; i < n.kids().size(); i++) out.retainAll(users(n.kids().get(i)));
                }
                case "exclusão" -> {
                    out.addAll(users(n.kids().get(0)));
                    out.removeAll(users(n.kids().get(1)));
                }
                default -> {
                    for (Node k : n.kids()) out.addAll(users(k));
                }
            }
            return out;
        }
    }
}
