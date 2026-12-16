package systemdesign.messaging.schemaregistry;

/**
 * Como o serializador escolhe o subject (a "linha do tempo" de versões que a compatibilidade vigia).
 * Nomes iguais aos do Confluent: TopicNameStrategy é o padrão.
 */
public enum SubjectStrategy {
    TOPIC_NAME {
        public String subject(String topic, Schema s) { return topic + "-value"; }
    },
    RECORD_NAME {
        public String subject(String topic, Schema s) { return s.name(); }
    },
    TOPIC_RECORD_NAME {
        public String subject(String topic, Schema s) { return topic + "-" + s.name(); }
    };

    public abstract String subject(String topic, Schema s);
}
