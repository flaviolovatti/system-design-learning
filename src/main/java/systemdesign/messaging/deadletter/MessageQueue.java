package systemdesign.messaging.deadletter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Uma fila no modelo do Amazon SQS: entrega "pelo menos uma vez" com VISIBILITY TIMEOUT.
 *
 *  send       a mensagem entra na fila, visível.
 *  receive    o consumidor pega a mensagem; ela fica INVISÍVEL por {@code visibilityMs}.
 *             Ninguém mais a recebe nesse tempo. O consumidor recebe um "receipt handle".
 *  delete     o consumidor terminou: apaga a mensagem usando o handle (é o "ack").
 *  (nada)     se o consumidor morrer ou falhar sem apagar, o timeout vence e a mensagem
 *             VOLTA a ficar visível. Outro consumidor a recebe: é a reentrega.
 *
 * Cada recebimento incrementa o receiveCount. Com uma REDRIVE POLICY, quando o receiveCount
 * passaria de {@code maxReceiveCount}, a mensagem vai para a DEAD-LETTER QUEUE em vez de ser
 * entregue de novo. É o que impede uma mensagem que nunca dá certo ("venenosa") de ser
 * reprocessada para sempre.
 *
 * Modo FIFO: as mensagens têm um grupo (ex.: o id do cliente). Dentro de um grupo, a ordem é
 * garantida, e por isso só UMA mensagem do grupo pode estar em processamento por vez. Uma
 * mensagem venenosa no começo do grupo bloqueia todas as que vêm depois (head-of-line blocking).
 *
 * Simplificação: um handle antigo (de um recebimento anterior) não apaga a mensagem.
 */
public final class MessageQueue {

    public record Message(String id, String body, String group, long sentAt) {}

    public record Received(Message message, String receiptHandle, int receiveCount) {}

    private static final class Entry {
        final Message msg;
        long visibleAt;
        int receiveCount;
        String handle;

        Entry(Message msg, long visibleAt) {
            this.msg = msg;
            this.visibleAt = visibleAt;
        }
    }

    private final String name;
    private final boolean fifo;
    private final int maxReceiveCount;           // 0 = sem DLQ
    private final MessageQueue dlq;
    private final LongSupplier now;
    private final Consumer<String> log;
    private final Map<String, Entry> entries = new LinkedHashMap<>();   // ordem de chegada
    private long seq, handles;
    long movedToDlq;

    public MessageQueue(String name, boolean fifo, int maxReceiveCount, MessageQueue dlq, LongSupplier now, Consumer<String> log) {
        this.name = name;
        this.fifo = fifo;
        this.maxReceiveCount = maxReceiveCount;
        this.dlq = dlq;
        this.now = now;
        this.log = log;
    }

    public String send(String body, String group) {
        String id = name + "-" + (++seq);
        entries.put(id, new Entry(new Message(id, body, group, now.getAsLong()), now.getAsLong()));
        return id;
    }

    public String send(String body) {
        return send(body, null);
    }

    /** Recebe até {@code max} mensagens visíveis e as esconde por {@code visibilityMs}. */
    public List<Received> receive(int max, long visibilityMs) {
        long t = now.getAsLong();
        List<Received> out = new ArrayList<>();
        Set<String> groupsSeen = new HashSet<>();
        if (fifo) {                                    // grupos com mensagem em processamento estão bloqueados
            for (Entry e : entries.values()) if (e.handle != null && e.visibleAt > t) groupsSeen.add(e.msg.group());
        }
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext() && out.size() < max) {
            Entry e = it.next();
            if (fifo) {
                if (groupsSeen.contains(e.msg.group())) continue;   // só a primeira do grupo pode sair
                groupsSeen.add(e.msg.group());
            }
            if (e.visibleAt > t) continue;
            e.receiveCount++;
            if (maxReceiveCount > 0 && e.receiveCount > maxReceiveCount) {      // redrive policy
                it.remove();
                movedToDlq++;
                dlq.send(e.msg.body(), e.msg.group());
                log.accept(String.format("t=%,7d  %s → DLQ depois de %d recebimentos (\"%s\")", t, e.msg.id(), maxReceiveCount, e.msg.body()));
                continue;
            }
            e.handle = "h" + (++handles);
            e.visibleAt = t + visibilityMs;
            out.add(new Received(e.msg, e.handle, e.receiveCount));
        }
        return out;
    }

    /** O ack. Só funciona com o handle do recebimento mais recente. */
    public boolean delete(String receiptHandle) {
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (receiptHandle.equals(e.handle)) {
                it.remove();
                return true;
            }
        }
        return false;
    }

    /** Muda quando a mensagem volta a ficar visível (para backoff, ou para estender o prazo). */
    public boolean changeVisibility(String receiptHandle, long delayMs) {
        for (Entry e : entries.values()) {
            if (receiptHandle.equals(e.handle)) {
                e.visibleAt = now.getAsLong() + delayMs;
                return true;
            }
        }
        return false;
    }

    /** Move todas as mensagens desta fila (a DLQ) de volta para {@code target}. */
    public int redriveTo(MessageQueue target) {
        int n = 0;
        for (Entry e : entries.values()) {
            target.send(e.msg.body(), e.msg.group());
            n++;
        }
        entries.clear();
        return n;
    }

    public int size() {
        return entries.size();
    }

    public int inFlight() {
        long t = now.getAsLong();
        return (int) entries.values().stream().filter(e -> e.handle != null && e.visibleAt > t).count();
    }

    public List<String> bodies() {
        return entries.values().stream().map(e -> e.msg.body()).toList();
    }

    public String describe(String id) {
        Entry e = entries.get(id);
        if (e == null) return id + ": apagada";
        long t = now.getAsLong();
        return String.format("%s: %s, recebida %d vez(es)%s", id, e.visibleAt > t ? "INVISÍVEL até t=" + String.format("%,d", e.visibleAt) : "visível",
                e.receiveCount, "");
    }
}
