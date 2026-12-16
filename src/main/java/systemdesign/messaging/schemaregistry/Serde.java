package systemdesign.messaging.schemaregistry;

import java.util.HashMap;
import java.util.Map;

/**
 * Serializador e desserializador do cliente: o produtor descobre o id uma vez; o consumidor
 * resolve id → esquema e guarda em cache (o esquema de um id nunca muda, então o cache não expira).
 */
public final class Serde {

    private Serde() { }

    public static class Serializer {
        final SchemaRegistry registry;
        final String subject;
        final Schema schema;
        final boolean autoRegister, cache;
        Integer id;

        public Serializer(SchemaRegistry registry, String subject, Schema schema, boolean autoRegister, boolean cache) {
            this.registry = registry; this.subject = subject; this.schema = schema;
            this.autoRegister = autoRegister; this.cache = cache;
        }

        public byte[] serialize(Map<String, Object> rec) {
            if (id == null || !cache) {
                if (autoRegister) {
                    SchemaRegistry.Result r = registry.register(subject, schema);
                    if (!r.ok()) throw new IllegalStateException("esquema recusado: " + r.problems());
                    id = r.id();
                } else {
                    id = registry.lookup(subject, schema);
                    if (id == null) throw new IllegalStateException("esquema não registrado em " + subject);
                }
            }
            return Codec.frame(id, Codec.encode(schema, rec));
        }
    }

    public static class Deserializer {
        final SchemaRegistry registry;
        final Schema reader;
        final boolean cache;
        final Map<Integer, Schema> known = new HashMap<>();
        public long registryCalls;

        public Deserializer(SchemaRegistry registry, Schema reader, boolean cache) {
            this.registry = registry; this.reader = reader; this.cache = cache;
        }

        public Codec.Decoded deserialize(byte[] msg) {
            int id = Codec.schemaId(msg);
            Schema writer = cache ? known.get(id) : null;
            if (writer == null) {
                registryCalls++;
                writer = registry.byId(id);
                if (cache) known.put(id, writer);
            }
            return Codec.decode(writer, reader, msg, Codec.HEADER);
        }
    }
}
