package systemdesign.messaging.schemaregistry;

import systemdesign.messaging.schemaregistry.Schema.Field;
import systemdesign.messaging.schemaregistry.Schema.Type;

import java.util.ArrayList;
import java.util.List;

/**
 * Regras de compatibilidade no estilo do Schema Registry, sobre a resolução writer × reader do Avro.
 * BACKWARD: o esquema novo lê dados escritos com o anterior (atualize consumidores primeiro).
 * FORWARD: o esquema anterior lê dados escritos com o novo (atualize produtores primeiro).
 * FULL: os dois. *_TRANSITIVE: contra todas as versões, não só a última.
 */
public final class Compatibility {

    public enum Mode { NONE, BACKWARD, BACKWARD_TRANSITIVE, FORWARD, FORWARD_TRANSITIVE, FULL, FULL_TRANSITIVE }

    private Compatibility() { }

    /** O tipo escrito pode ser lido como o tipo do leitor? (promoções do Avro, reduzidas aos tipos deste modelo) */
    static boolean promotable(Type writer, Type reader) {
        if (writer == reader) return true;
        return (writer == Type.INT && (reader == Type.LONG || reader == Type.DOUBLE))
                || (writer == Type.LONG && reader == Type.DOUBLE);
    }

    /** Campo do escritor que alimenta o campo do leitor: mesmo nome ou um alias declarado pelo leitor. */
    static Field source(Schema writer, Field readerField) {
        Field w = writer.field(readerField.name());
        if (w != null) return w;
        for (String a : readerField.aliases()) if ((w = writer.field(a)) != null) return w;
        return null;
    }

    /** Problemas para um leitor com {@code reader} decodificar dados escritos com {@code writer}; vazio = compatível. */
    public static List<String> canRead(Schema reader, Schema writer) {
        List<String> p = new ArrayList<>();
        if (!reader.name().equals(writer.name()))
            p.add("record " + writer.name() + " lido como " + reader.name() + " (nomes diferentes)");
        for (Field rf : reader.fields()) {
            Field wf = source(writer, rf);
            if (wf == null) {
                if (!rf.hasDefault()) p.add("campo '" + rf.name() + "' não existe nos dados e não tem default");
            } else if (!promotable(wf.type(), rf.type())) {
                p.add("campo '" + rf.name() + "' escrito como " + wf.type().name().toLowerCase()
                        + " e lido como " + rf.type().name().toLowerCase());
            }
        }
        return p;
    }

    /** Verifica {@code candidate} contra as versões já registradas (mais antiga primeiro). */
    public static List<String> check(Mode mode, Schema candidate, List<Schema> previous) {
        List<String> p = new ArrayList<>();
        if (mode == Mode.NONE || previous.isEmpty()) return p;
        boolean transitive = mode.name().endsWith("TRANSITIVE");
        boolean back = mode.name().startsWith("BACKWARD") || mode.name().startsWith("FULL");
        boolean fwd = mode.name().startsWith("FORWARD") || mode.name().startsWith("FULL");
        int from = transitive ? 0 : previous.size() - 1;
        int next = previous.size() + 1;
        for (int i = previous.size() - 1; i >= from; i--) {
            Schema old = previous.get(i);
            if (back) for (String s : canRead(candidate, old)) p.add("v" + next + " lendo dados da v" + (i + 1) + ": " + s);
            if (fwd) for (String s : canRead(old, candidate)) p.add("v" + (i + 1) + " lendo dados da v" + next + ": " + s);
        }
        return p;
    }
}
