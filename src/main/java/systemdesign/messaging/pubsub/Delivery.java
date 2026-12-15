package systemdesign.messaging.pubsub;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Entrega de uma assinatura a um consumidor, no tempo simulado em ms (relógio do laço, sem sleep):
 * push sem controle de fluxo, push com controle de fluxo, pull curto e pull longo.
 * Um worker, serviço de serviceMs por mensagem.
 */
public final class Delivery {

    public enum Mode { PUSH_NO_FLOW, PUSH_FLOW, PULL_SHORT, PULL_LONG }

    public record Result(Mode mode, int msgs, long attempts, long rejected, long polls, long emptyPolls,
                         double p50, double p99) {
    }

    public static Result run(Mode mode, double ratePerSec, long durationMs, int serviceMs, long seed) {
        Random rnd = new Random(seed);
        List<Long> arrivals = new ArrayList<>();
        double t = 0;
        while (true) {
            t += -Math.log(1 - rnd.nextDouble()) * 1000.0 / ratePerSec;
            if (t >= durationMs) break;
            arrivals.add((long) t);
        }
        int n = arrivals.size();
        long[] nextTry = new long[n];          // push sem fluxo: quando tentar de novo
        int[] tries = new int[n];
        long[] start = new long[n];
        Arrays.fill(start, -1);
        ArrayDeque<Integer> brokerQueue = new ArrayDeque<>();   // prontas no broker (FIFO)
        List<Integer> retrying = new ArrayList<>();             // push sem fluxo, aguardando backoff
        ArrayDeque<Integer> localBatch = new ArrayDeque<>();    // pull: lote já recebido pelo consumidor
        long busyUntil = 0, attempts = 0, rejected = 0, polls = 0, emptyPolls = 0;
        long nextPollAt = 0;            // pull curto: próxima consulta
        boolean longPollOpen = false;   // pull longo: requisição pendurada no broker
        long longPollOpenedAt = 0;
        int next = 0, started = 0;
        final int batch = 10, pollIntervalMs = 500, longWaitMs = 20_000;

        for (long now = 0; started < n; now++) {
            while (next < n && arrivals.get(next) <= now) {
                if (mode == Mode.PUSH_NO_FLOW) { nextTry[next] = now; retrying.add(next); }
                else brokerQueue.addLast(next);
                next++;
            }
            boolean free = now >= busyUntil;
            switch (mode) {
                case PUSH_NO_FLOW -> {
                    // o broker empurra cada mensagem assim que chega (ou quando vence o backoff)
                    for (int k = 0; k < retrying.size(); k++) {
                        int id = retrying.get(k);
                        if (nextTry[id] > now) continue;
                        attempts++;
                        tries[id]++;
                        if (now >= busyUntil) {
                            start[id] = now; busyUntil = now + serviceMs; started++;
                            retrying.remove(k--);
                        } else {
                            rejected++;   // consumidor ocupado responde 503; backoff exponencial
                            nextTry[id] = now + Math.min(100L << Math.min(tries[id] - 1, 10), 10_000);
                        }
                    }
                }
                case PUSH_FLOW -> {
                    // no máximo 1 mensagem pendente sem ack: o broker só empurra quando o consumidor libera
                    if (free && !brokerQueue.isEmpty()) {
                        int id = brokerQueue.pollFirst();
                        attempts++; start[id] = now; busyUntil = now + serviceMs; started++;
                    }
                }
                case PULL_SHORT, PULL_LONG -> {
                    if (!free) break;
                    if (!localBatch.isEmpty()) {
                        int id = localBatch.pollFirst();
                        start[id] = now; busyUntil = now + serviceMs; started++;
                        break;
                    }
                    if (mode == Mode.PULL_SHORT) {
                        if (now < nextPollAt) break;
                        polls++;
                        if (brokerQueue.isEmpty()) { emptyPolls++; nextPollAt = now + pollIntervalMs; break; }
                    } else {
                        if (!longPollOpen) { polls++; longPollOpen = true; longPollOpenedAt = now; }
                        if (brokerQueue.isEmpty()) {
                            if (now - longPollOpenedAt >= longWaitMs) { emptyPolls++; longPollOpen = false; }
                            break;
                        }
                        longPollOpen = false;
                    }
                    attempts++;
                    for (int b = 0; b < batch && !brokerQueue.isEmpty(); b++) localBatch.addLast(brokerQueue.pollFirst());
                    int id = localBatch.pollFirst();
                    start[id] = now; busyUntil = now + serviceMs; started++;
                }
            }
        }
        double[] lat = new double[n];
        for (int i = 0; i < n; i++) lat[i] = start[i] - arrivals.get(i);
        Arrays.sort(lat);
        return new Result(mode, n, attempts, rejected, polls, emptyPolls, pct(lat, 0.50), pct(lat, 0.99));
    }

    static double pct(double[] sorted, double q) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(q * sorted.length) - 1)];
    }
}
