package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.PriorityQueue;

/**
 * Prioridade no broker e prefetch no consumidor. O broker entrega a mensagem de maior prioridade entre as que
 * ainda não entregou, mas o consumidor já tem um buffer FIFO de mensagens entregues e não confirmadas
 * (até {@code prefetch}). A alta que chega espera tudo o que já está no buffer.
 */
public final class PrefetchModel {

    record Msg(int prio, long seq, long arrival) {
    }

    /**
     * Backlog de {@code backlog} mensagens baixas em t=0; uma alta chega em {@code highAt}; serviço de
     * {@code serviceMs}. prefetch 0 = ilimitado. Devolve a espera da alta, em ms.
     */
    public static long brokerPriority(int backlog, long highAt, int serviceMs, int prefetch) {
        PriorityQueue<Msg> broker = new PriorityQueue<>((a, b) -> a.prio != b.prio
                ? Integer.compare(a.prio, b.prio) : Long.compare(a.seq, b.seq));
        ArrayDeque<Msg> buffer = new ArrayDeque<>();
        long seq = 0;
        for (int i = 0; i < backlog; i++) {
            broker.add(new Msg(1, seq++, 0));
        }
        int unacked = 0;
        long busyUntil = 0;
        boolean busy = false;
        for (long t = 0; ; t++) {
            if (t == highAt) {
                broker.add(new Msg(0, seq++, t));
            }
            if (busy && busyUntil <= t) {
                busy = false;
                unacked--;                      // ack
            }
            while (!broker.isEmpty() && (prefetch == 0 || unacked < prefetch)) {
                buffer.add(broker.poll());
                unacked++;
            }
            if (!busy && !buffer.isEmpty()) {
                Msg m = buffer.poll();
                if (m.prio == 0) {
                    return t - m.arrival;
                }
                busy = true;
                busyUntil = t + serviceMs;
            }
        }
    }

    /**
     * Duas filas (sem prioridade no broker): o consumidor busca um lote da fila alta se ela tiver algo, senão
     * da baixa, e processa o lote inteiro antes de buscar de novo. Devolve a espera da alta, em ms.
     */
    public static long twoQueues(int backlog, long highAt, int serviceMs, int batch) {
        int low = backlog;
        boolean highWaiting = false;
        int inBatch = 0;
        boolean highInBatch = false;
        long busyUntil = 0;
        for (long t = 0; ; t++) {
            if (t == highAt) {
                highWaiting = true;
            }
            if (busyUntil <= t) {
                if (inBatch == 0) {             // lote acabou: nova busca
                    if (highWaiting) {
                        highWaiting = false;
                        highInBatch = true;
                        inBatch = 1;
                    } else if (low > 0) {
                        int take = Math.min(batch, low);
                        low -= take;
                        inBatch = take;
                    }
                }
                if (inBatch > 0) {
                    if (highInBatch) {
                        return t - highAt;
                    }
                    inBatch--;
                    busyUntil = t + serviceMs;
                }
            }
        }
    }
}
