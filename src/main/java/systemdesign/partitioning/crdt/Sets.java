package systemdesign.partitioning.crdt;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Conjuntos: G-Set, 2P-Set e OR-Set. */
final class Sets {

    private Sets() {
    }

    /** G-Set: só adiciona. merge = união. */
    static final class GSet implements Crdt<GSet> {
        final Set<String> items = new TreeSet<>();

        void add(String e) {
            items.add(e);
        }

        public GSet merge(GSet o) {
            GSet out = copy();
            out.items.addAll(o.items);
            return out;
        }

        public GSet copy() {
            GSet c = new GSet();
            c.items.addAll(items);
            return c;
        }

        public int sizeBytes() {
            return items.stream().mapToInt(String::length).sum();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof GSet g && g.items.equals(items);
        }

        @Override
        public int hashCode() {
            return items.hashCode();
        }
    }

    /**
     * 2P-Set: um G-Set de adicionados e um G-Set de removidos (tombstones).
     * Está no conjunto quem foi adicionado e não removido. Remoção é PARA SEMPRE: depois de remover
     * "leite", adicionar "leite" de novo não tem efeito, porque o tombstone também só cresce.
     */
    static final class TwoPSet implements Crdt<TwoPSet> {
        GSet added = new GSet(), removed = new GSet();

        void add(String e) {
            added.add(e);
        }

        void remove(String e) {
            if (added.items.contains(e)) removed.add(e);
        }

        Set<String> elements() {
            Set<String> s = new TreeSet<>(added.items);
            s.removeAll(removed.items);
            return s;
        }

        public TwoPSet merge(TwoPSet o) {
            TwoPSet out = new TwoPSet();
            out.added = added.merge(o.added);
            out.removed = removed.merge(o.removed);
            return out;
        }

        public TwoPSet copy() {
            TwoPSet c = new TwoPSet();
            c.added = added.copy();
            c.removed = removed.copy();
            return c;
        }

        public int sizeBytes() {
            return added.sizeBytes() + removed.sizeBytes();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof TwoPSet t && t.added.equals(added) && t.removed.equals(removed);
        }

        @Override
        public int hashCode() {
            return Objects.hash(added, removed);
        }
    }

    /**
     * OR-Set (observed-remove set): cada add ganha uma TAG única (réplica + contador).
     * Remover apaga só as tags que esta réplica JÁ VIU para aquele elemento. Um add concorrente
     * (com uma tag que o remove não viu) sobrevive: "add vence". E re-adicionar funciona, porque
     * gera uma tag nova.
     *
     * O preço: as tags removidas viram tombstones, e o estado cresce com o histórico, não com o
     * tamanho do conjunto (o cenário 7 mede isso).
     */
    static final class OrSet implements Crdt<OrSet> {
        final Map<String, Set<String>> adds = new TreeMap<>();   // elemento → tags vistas
        final Set<String> tombstones = new TreeSet<>();          // tags removidas
        final Map<String, Long> nextTag = new TreeMap<>();

        void add(String replica, String e) {
            long n = nextTag.merge(replica, 1L, Long::sum);
            adds.computeIfAbsent(e, k -> new TreeSet<>()).add(replica + ":" + n);
        }

        void remove(String e) {
            Set<String> seen = adds.get(e);
            if (seen != null) tombstones.addAll(seen);
        }

        boolean contains(String e) {
            Set<String> tags = adds.get(e);
            return tags != null && tags.stream().anyMatch(t -> !tombstones.contains(t));
        }

        Set<String> elements() {
            Set<String> s = new TreeSet<>();
            for (String e : adds.keySet()) if (contains(e)) s.add(e);
            return s;
        }

        int tagCount() {
            return adds.values().stream().mapToInt(Set::size).sum();
        }

        public OrSet merge(OrSet o) {
            OrSet out = copy();
            o.adds.forEach((e, tags) -> out.adds.computeIfAbsent(e, k -> new TreeSet<>()).addAll(tags));
            out.tombstones.addAll(o.tombstones);
            o.nextTag.forEach((r, n) -> out.nextTag.merge(r, n, Math::max));
            return out;
        }

        public OrSet copy() {
            OrSet c = new OrSet();
            adds.forEach((e, tags) -> c.adds.put(e, new TreeSet<>(tags)));
            c.tombstones.addAll(tombstones);
            c.nextTag.putAll(nextTag);
            return c;
        }

        public int sizeBytes() {
            int s = 0;
            for (Map.Entry<String, Set<String>> e : adds.entrySet()) s += e.getKey().length() + e.getValue().size() * 12;
            return s + tombstones.size() * 12;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof OrSet x && x.adds.equals(adds) && x.tombstones.equals(tombstones);
        }

        @Override
        public int hashCode() {
            return Objects.hash(adds, tombstones);
        }
    }
}
