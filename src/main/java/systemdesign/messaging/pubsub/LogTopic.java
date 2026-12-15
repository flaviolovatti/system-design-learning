package systemdesign.messaging.pubsub;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fan-out NA LEITURA (estilo Kafka): uma única cópia num log; cada assinante guarda só um offset.
 * Filtrar é trabalho do consumidor: ele lê tudo e descarta o que não quer.
 */
public final class LogTopic {

    public final List<Message> log = new ArrayList<>();
    public final Map<String, Integer> offsets = new HashMap<>();
    public long storedBytes, recordsRead;

    public void append(Message m) {
        log.add(m);
        storedBytes += m.bytes();
    }

    public void subscribe(String name) {
        offsets.put(name, 0);
    }

    /** Lê até max registros a partir do offset do assinante e devolve os que passam no filtro. */
    public List<Message> read(String name, Filter f, int max) {
        int off = offsets.get(name);
        List<Message> out = new ArrayList<>();
        int end = Math.min(log.size(), off + max);
        for (int i = off; i < end; i++) {
            recordsRead++;       // lê tudo...
            if (f.matches(log.get(i).attrs())) out.add(log.get(i));
        }
        offsets.put(name, end);  // ...e só avança o offset
        return out;
    }
}
