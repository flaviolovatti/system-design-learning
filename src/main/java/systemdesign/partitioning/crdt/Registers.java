package systemdesign.partitioning.crdt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Registradores (um valor só): LWW-Register e MV-Register. */
final class Registers {

    private Registers() {
    }

    /**
     * LWW-Register (last-writer-wins): guarda o valor com o maior (timestamp, réplica).
     * É um CRDT válido (máximo de um par ordenado), mas "o último" é decidido pelo RELÓGIO de quem
     * escreveu. Um relógio atrasado faz uma escrita nova perder para uma velha, em silêncio.
     * É o que Cassandra faz por coluna.
     */
    static final class LwwRegister implements Crdt<LwwRegister> {
        String value;
        long timestamp = Long.MIN_VALUE;
        String replica = "";

        void set(String v, long ts, String r) {
            if (ts > timestamp || (ts == timestamp && r.compareTo(replica) > 0)) {
                value = v;
                timestamp = ts;
                replica = r;
            }
        }

        public LwwRegister merge(LwwRegister o) {
            LwwRegister out = copy();
            out.set(o.value, o.timestamp, o.replica);
            return out;
        }

        public LwwRegister copy() {
            LwwRegister c = new LwwRegister();
            c.value = value;
            c.timestamp = timestamp;
            c.replica = replica;
            return c;
        }

        public int sizeBytes() {
            return (value == null ? 0 : value.length()) + 16;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof LwwRegister l && Objects.equals(l.value, value) && l.timestamp == timestamp && l.replica.equals(replica);
        }

        @Override
        public int hashCode() {
            return Objects.hash(value, timestamp, replica);
        }
    }

    /**
     * MV-Register (multi-value): cada valor carrega um version vector (o vector clock do exemplo 10).
     * Escrever cobre tudo o que a réplica já viu. No merge, um valor só some se outro o DOMINA
     * (aconteceu depois dele). Escritas concorrentes sobrevivem juntas, como "irmãos" (siblings),
     * e a aplicação decide (como o carrinho do Dynamo, que juntava os itens).
     */
    static final class MvRegister implements Crdt<MvRegister> {
        record Versioned(String value, Map<String, Long> vv) {
        }

        final List<Versioned> values = new ArrayList<>();

        void set(String v, String replica) {
            Map<String, Long> vv = new TreeMap<>();
            for (Versioned x : values) x.vv().forEach((r, c) -> vv.merge(r, c, Math::max));
            vv.merge(replica, 1L, Long::sum);
            values.clear();
            values.add(new Versioned(v, vv));
        }

        List<String> read() {
            return values.stream().map(Versioned::value).sorted().toList();
        }

        public MvRegister merge(MvRegister o) {
            List<Versioned> all = new ArrayList<>(values);
            for (Versioned x : o.values) if (!all.contains(x)) all.add(x);
            MvRegister out = new MvRegister();
            for (Versioned x : all) {
                boolean dominated = all.stream().anyMatch(y -> y != x && dominates(y.vv(), x.vv()));
                if (!dominated) out.values.add(x);
            }
            out.values.sort((a, b) -> a.value().compareTo(b.value()) != 0 ? a.value().compareTo(b.value()) : a.vv().toString().compareTo(b.vv().toString()));
            return out;
        }

        /** a domina b: a >= b em todas as entradas e a != b. */
        static boolean dominates(Map<String, Long> a, Map<String, Long> b) {
            if (a.equals(b)) return false;
            for (Map.Entry<String, Long> e : b.entrySet()) if (a.getOrDefault(e.getKey(), 0L) < e.getValue()) return false;
            return true;
        }

        public MvRegister copy() {
            MvRegister c = new MvRegister();
            c.values.addAll(values);
            return c;
        }

        public int sizeBytes() {
            return values.stream().mapToInt(v -> v.value().length() + v.vv().size() * 16).sum();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof MvRegister m && new java.util.HashSet<>(m.values).equals(new java.util.HashSet<>(values));
        }

        @Override
        public int hashCode() {
            return new java.util.HashSet<>(values).hashCode();
        }
    }
}
