package systemdesign.partitioning.quorum;

/**
 * Um valor com versão LWW (last-write-wins): timestamp e, para desempate, quem escreveu.
 *
 * LWW é o que o Cassandra faz: entre duas versões, vence a de maior timestamp. É simples e
 * converge sempre, mas escritas CONCORRENTES perdem dados silenciosamente: uma delas some
 * (Cenário 6). Para detectar concorrência é preciso vector clock ({@link VectorClock}).
 */
public record Versioned(String value, long timestamp, String writer) implements Comparable<Versioned> {

    @Override
    public int compareTo(Versioned o) {
        int c = Long.compare(timestamp, o.timestamp);
        return c != 0 ? c : writer.compareTo(o.writer);
    }

    public boolean newerThan(Versioned o) {
        return o == null || compareTo(o) > 0;
    }

    @Override
    public String toString() {
        return value + "@" + timestamp;
    }
}
