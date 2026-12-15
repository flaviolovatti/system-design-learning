package systemdesign.messaging.pubsub;

import java.util.ArrayList;
import java.util.List;

/**
 * Fan-out NA ESCRITA (estilo SNS → filas SQS, ou Pub/Sub): a publicação grava uma cópia
 * em cada assinatura cujo filtro aceita a mensagem. Cada assinatura tem fila, acks e backlog próprios.
 */
public final class FanoutTopic {

    public final List<Subscription> subs = new ArrayList<>();
    public long published, copiesWritten, filterEvaluations;

    public Subscription subscribe(Subscription s) {
        subs.add(s);
        return s;
    }

    public void publish(Message m) {
        published++;
        for (Subscription s : subs) {
            filterEvaluations++;
            if (!s.filter.matches(m.attrs())) continue;
            s.offer(m);          // uma cópia por assinatura
            copiesWritten++;
        }
    }
}
