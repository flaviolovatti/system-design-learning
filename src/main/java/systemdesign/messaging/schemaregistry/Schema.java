package systemdesign.messaging.schemaregistry;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Esquema de um record no estilo Avro, reduzido ao que importa para evolução: nome, campos em ordem,
 * tipo, default opcional e aliases (nomes antigos que o leitor aceita).
 */
public record Schema(String name, List<Field> fields) {

    public enum Type { INT, LONG, DOUBLE, STRING, BOOLEAN }

    /** {@code defaultValue == null} significa "sem default". */
    public record Field(String name, Type type, Object defaultValue, List<String> aliases) {
        public boolean hasDefault() { return defaultValue != null; }

        String show() {
            String s = name + ":" + type.name().toLowerCase();
            if (hasDefault()) s += "=" + (defaultValue instanceof String str ? "\"" + str + "\"" : defaultValue);
            if (!aliases.isEmpty()) s += " (alias " + String.join(",", aliases) + ")";
            return s;
        }
    }

    public static Field f(String name, Type type) { return new Field(name, type, null, List.of()); }

    public static Field f(String name, Type type, Object def) { return new Field(name, type, def, List.of()); }

    public static Field alias(Field base, String... aliases) {
        return new Field(base.name(), base.type(), base.defaultValue(), List.of(aliases));
    }

    public static Schema of(String name, Field... fields) { return new Schema(name, List.of(fields)); }

    public Field field(String n) {
        for (Field x : fields) if (x.name().equals(n)) return x;
        return null;
    }

    public Schema add(Field x) {
        List<Field> l = new ArrayList<>(fields);
        l.add(x);
        return new Schema(name, List.copyOf(l));
    }

    public Schema remove(String n) {
        return new Schema(name, fields.stream().filter(x -> !x.name().equals(n)).toList());
    }

    public Schema replace(String n, Field x) {
        return new Schema(name, fields.stream().map(y -> y.name().equals(n) ? x : y).toList());
    }

    /** Forma canônica usada para deduplicar: o mesmo texto recebe o mesmo id global. */
    public String canonical() { return show(); }

    public String show() {
        return name + " {" + fields.stream().map(Field::show).collect(Collectors.joining(", ")) + "}";
    }

    @Override
    public String toString() { return show(); }
}
