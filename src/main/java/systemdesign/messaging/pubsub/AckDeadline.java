package systemdesign.messaging.pubsub;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * At-least-once com prazo de ack: a mensagem entregue fica "emprestada" ao consumidor até o prazo.
 * Sem ack no prazo, o broker a entrega de novo — mesmo que o primeiro consumidor ainda esteja trabalhando.
 * Tempo simulado em passos de 100 ms.
 */
public final class AckDeadline {

    public record Result(String label, int messages, long executions, long redeliveries,
                         long duplicateExecutions, long effectsWithoutDedup, long effectsWithDedup, long drainMs) {
    }

    private static final class Lease {
        final int msg; final int worker; long deadline; boolean expired;
        Lease(int msg, int worker, long deadline) { this.msg = msg; this.worker = worker; this.deadline = deadline; }
    }

    /**
     * @param extendLease consumidor renova o prazo enquanto processa (modifyAckDeadline / ChangeMessageVisibility)
     * @param crashProb   probabilidade de o worker cair DEPOIS de aplicar o efeito e ANTES do ack
     */
    public static Result run(String label, int messages, int workers, long deadlineMs,
                             boolean extendLease, double crashProb, long seed) {
        Random rnd = new Random(seed);
        long[] work = new long[messages];
        for (int i = 0; i < messages; i++) work[i] = rnd.nextDouble() < 0.05 ? 15_000 : 2_000;
        ArrayDeque<Integer> ready = new ArrayDeque<>();
        for (int i = 0; i < messages; i++) ready.add(i);
        boolean[] acked = new boolean[messages];
        int ackedCount = 0;
        Lease[] holding = new Lease[workers];
        long[] finishAt = new long[workers];
        List<Lease> leases = new ArrayList<>();
        Set<Integer> dedup = new HashSet<>();      // tabela de ids já aplicados (consumidor idempotente)
        long executions = 0, redeliveries = 0, effectsDedup = 0, now = 0;
        final long step = 100;

        while (ackedCount < messages) {
            // 1) prazos vencidos voltam para a fila
            for (Lease l : leases) {
                if (l.expired || acked[l.msg] || now < l.deadline) continue;
                l.expired = true;
                ready.addFirst(l.msg);   // reentrega volta logo, na frente da fila
                redeliveries++;
            }
            leases.removeIf(l -> l.expired || acked[l.msg]);
            // 2) workers terminam: efeito aplicado; depois ack (ou queda antes do ack)
            for (int w = 0; w < workers; w++) {
                Lease l = holding[w];
                if (l == null || now < finishAt[w]) continue;
                executions++;
                if (dedup.add(l.msg)) effectsDedup++;
                holding[w] = null;
                if (rnd.nextDouble() < crashProb) continue;   // caiu: sem ack, a lease vai vencer
                if (!acked[l.msg]) { acked[l.msg] = true; ackedCount++; }
            }
            // 3) renovação da lease de quem ainda está trabalhando
            if (extendLease) {
                for (Lease l : holding) if (l != null && !l.expired) l.deadline = now + deadlineMs;
            }
            // 4) workers livres puxam a próxima
            for (int w = 0; w < workers; w++) {
                if (holding[w] != null) continue;
                Integer m = null;
                while (!ready.isEmpty()) { m = ready.pollFirst(); if (!acked[m]) break; m = null; }
                if (m == null) break;
                Lease l = new Lease(m, w, now + deadlineMs);
                leases.add(l);
                holding[w] = l;
                finishAt[w] = now + work[m];
            }
            now += step;
        }
        // execuções ainda em curso quando a última mensagem foi confirmada também aplicam o efeito
        for (int w = 0; w < workers; w++) {
            if (holding[w] != null) { executions++; if (dedup.add(holding[w].msg)) effectsDedup++; }
        }
        return new Result(label, messages, executions, redeliveries, executions - messages, executions, effectsDedup, now);
    }
}
