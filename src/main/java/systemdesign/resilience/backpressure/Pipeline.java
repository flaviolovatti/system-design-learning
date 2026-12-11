package systemdesign.resilience.backpressure;

import java.util.ArrayDeque;

/**
 * Produtor rápido (1.000 mensagens/s) ligado a um consumidor lento (400/s), em passos de 10 ms.
 *
 * Três formas de ligar os dois:
 *  - PUSH, buffer ilimitado: o produtor empurra e o buffer cresce para sempre (memória, latência).
 *  - PUSH, buffer limitado: o que não cabe é descartado. Memória fixa, mas perde dados.
 *  - PULL / créditos (reactive streams {@code request(n)}, janela do TCP, consumidor do Kafka):
 *    o consumidor diz quanto aguenta, e o produtor só manda isso. O excesso fica na ORIGEM,
 *    que precisa conseguir esperar (um arquivo, um tópico, uma tabela), em vez de ocupar memória no meio.
 */
final class Pipeline {

    enum Mode { PUSH_UNBOUNDED, PUSH_DROP, PULL }

    record Snapshot(double t, long buffer, long dropped, long consumed, long waitingAtSource, double ageMs) {
    }

    private Pipeline() {
    }

    static java.util.List<Snapshot> run(Mode mode, int bufferLimit, double seconds, double... sampleAt) {
        final double tick = 10, produceRate = 1000, consumeRate = 400;
        ArrayDeque<long[]> buffer = new ArrayDeque<>();     // {instante em que foi produzida (ms), quantidade}
        long size = 0, dropped = 0, consumed = 0, waitingAtSource = 0;
        double produceAcc = 0, consumeAcc = 0, lastAge = 0;
        java.util.List<Snapshot> out = new java.util.ArrayList<>();
        int next = 0;
        for (double t = tick; t <= seconds * 1000 + 1e-9; t += tick) {
            produceAcc += produceRate * tick / 1000;
            long want = (long) produceAcc;
            produceAcc -= want;
            waitingAtSource += want;                         // tudo que a origem já tem para mandar
            long send = switch (mode) {
                case PUSH_UNBOUNDED, PUSH_DROP -> waitingAtSource;
                case PULL -> Math.min(waitingAtSource, bufferLimit - size);   // créditos = espaço livre
            };
            waitingAtSource -= send;
            long accepted = mode == Mode.PUSH_DROP ? Math.min(send, bufferLimit - size) : send;
            dropped += send - accepted;
            if (accepted > 0) {
                buffer.addLast(new long[]{(long) t, accepted});
                size += accepted;
            }
            consumeAcc += consumeRate * tick / 1000;
            long take = Math.min((long) consumeAcc, size);
            consumeAcc -= take;
            consumed += take;
            size -= take;
            while (take > 0) {
                long[] head = buffer.peekFirst();
                long n = Math.min(take, head[1]);
                lastAge = t - head[0];
                head[1] -= n;
                take -= n;
                if (head[1] == 0) buffer.pollFirst();
            }
            if (next < sampleAt.length && t >= sampleAt[next] * 1000 - 1e-9) {
                out.add(new Snapshot(t / 1000, size, dropped, consumed, waitingAtSource, lastAge));
                next++;
            }
        }
        return out;
    }
}
