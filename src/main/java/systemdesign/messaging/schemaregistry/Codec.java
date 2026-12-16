package systemdesign.messaging.schemaregistry;

import systemdesign.messaging.schemaregistry.Schema.Field;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Binário no estilo Avro (sem nomes de campos: só valores na ordem do esquema; int/long em zigzag varint,
 * double em 8 bytes, string com tamanho + UTF-8) e o enquadramento do Confluent:
 * byte mágico 0, id do esquema em 4 bytes big-endian, corpo.
 */
public final class Codec {

    public static final int HEADER = 5;

    public record Decoded(Map<String, Object> value, List<String> defaulted, List<String> ignored, List<String> promoted) { }

    public static class IncompatibleException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        IncompatibleException(String m) { super(m); }
    }

    private Codec() { }

    public static byte[] encode(Schema s, Map<String, Object> rec) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Field f : s.fields()) {
            Object v = rec.containsKey(f.name()) ? rec.get(f.name()) : f.defaultValue();
            if (v == null) throw new IllegalArgumentException("campo obrigatório ausente: " + f.name());
            switch (f.type()) {
                case INT -> varint(out, zigzag(((Number) v).intValue()));
                case LONG -> varint(out, zigzag(((Number) v).longValue()));
                case DOUBLE -> {
                    long bits = Double.doubleToLongBits(((Number) v).doubleValue());
                    for (int i = 0; i < 8; i++) out.write((int) (bits >>> (8 * i)));   // little-endian, como o Avro
                }
                case STRING -> {
                    byte[] b = ((String) v).getBytes(StandardCharsets.UTF_8);
                    varint(out, zigzag(b.length));
                    out.writeBytes(b);
                }
                case BOOLEAN -> out.write((Boolean) v ? 1 : 0);
            }
        }
        return out.toByteArray();
    }

    public static byte[] frame(int schemaId, byte[] body) {
        byte[] m = new byte[HEADER + body.length];
        m[0] = 0;
        m[1] = (byte) (schemaId >>> 24); m[2] = (byte) (schemaId >>> 16); m[3] = (byte) (schemaId >>> 8); m[4] = (byte) schemaId;
        System.arraycopy(body, 0, m, HEADER, body.length);
        return m;
    }

    public static int schemaId(byte[] msg) {
        if (msg[0] != 0) throw new IllegalArgumentException("byte mágico desconhecido");
        return ((msg[1] & 0xFF) << 24) | ((msg[2] & 0xFF) << 16) | ((msg[3] & 0xFF) << 8) | (msg[4] & 0xFF);
    }

    /** Lê com o esquema do escritor e entrega no formato do leitor: promove tipos, preenche defaults, ignora extras. */
    public static Decoded decode(Schema writer, Schema reader, byte[] buf, int offset) {
        int[] pos = {offset};
        Map<String, Object> written = new LinkedHashMap<>();
        for (Field f : writer.fields()) {
            Object v = switch (f.type()) {
                case INT -> (int) unzigzag(readVarint(buf, pos));
                case LONG -> unzigzag(readVarint(buf, pos));
                case DOUBLE -> {
                    long bits = 0;
                    for (int i = 0; i < 8; i++) bits |= (buf[pos[0]++] & 0xFFL) << (8 * i);
                    yield Double.longBitsToDouble(bits);
                }
                case STRING -> {
                    int n = (int) unzigzag(readVarint(buf, pos));
                    String s = new String(buf, pos[0], n, StandardCharsets.UTF_8);
                    pos[0] += n;
                    yield s;
                }
                case BOOLEAN -> buf[pos[0]++] != 0;
            };
            written.put(f.name(), v);
        }
        if (!reader.name().equals(writer.name()))
            throw new IncompatibleException("record " + writer.name() + " lido como " + reader.name());
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> defaulted = new ArrayList<>(), promoted = new ArrayList<>();
        Set<String> used = new LinkedHashSet<>();
        for (Field rf : reader.fields()) {
            Field wf = Compatibility.source(writer, rf);
            if (wf == null) {
                if (!rf.hasDefault()) throw new IncompatibleException("campo '" + rf.name() + "' ausente e sem default");
                out.put(rf.name(), rf.defaultValue());
                defaulted.add(rf.name());
                continue;
            }
            if (!Compatibility.promotable(wf.type(), rf.type()))
                throw new IncompatibleException("campo '" + rf.name() + "': " + wf.type() + " → " + rf.type());
            used.add(wf.name());
            Object v = written.get(wf.name());
            if (wf.type() != rf.type()) {
                v = switch (rf.type()) {
                    case LONG -> ((Number) v).longValue();
                    case DOUBLE -> ((Number) v).doubleValue();
                    default -> v;
                };
                promoted.add(rf.name());
            }
            out.put(rf.name(), v);
        }
        List<String> ignored = new ArrayList<>();
        for (String n : written.keySet()) if (!used.contains(n)) ignored.add(n);
        return new Decoded(out, defaulted, ignored, promoted);
    }

    /** JSON compacto com nomes de campos, para comparar tamanho. */
    public static String json(Schema s, Map<String, Object> rec) {
        StringBuilder sb = new StringBuilder("{");
        for (Field f : s.fields()) {
            if (sb.length() > 1) sb.append(',');
            Object v = rec.containsKey(f.name()) ? rec.get(f.name()) : f.defaultValue();
            sb.append('"').append(f.name()).append("\":");
            sb.append(v instanceof String str ? "\"" + str + "\"" : String.valueOf(v));
        }
        return sb.append('}').toString();
    }

    static long zigzag(long n) { return (n << 1) ^ (n >> 63); }

    static long unzigzag(long n) { return (n >>> 1) ^ -(n & 1); }

    static void varint(ByteArrayOutputStream out, long v) {
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    static long readVarint(byte[] b, int[] pos) {
        long r = 0;
        int shift = 0;
        while (true) {
            int x = b[pos[0]++] & 0xFF;
            r |= (long) (x & 0x7F) << shift;
            if ((x & 0x80) == 0) return r;
            shift += 7;
        }
    }
}
