package systemdesign.messaging.pubsub;

import java.util.Random;

/**
 * Vários consumidores dentro da MESMA assinatura dividem o trabalho.
 * Log particionado (estilo Kafka): cada partição pertence a um consumidor; acima de P consumidores, sobram ociosos.
 * Fila compartilhada (estilo SQS / Pub/Sub sem chave): qualquer consumidor pega qualquer mensagem.
 */
public final class ConsumerGroups {

    public record Result(int consumers, long partitionedMs, int idle, long sharedMs) {
    }

    /** contagem de mensagens por partição, com uma fração hotShare numa única chave */
    public static long[] perPartition(int messages, int partitions, double hotShare, long seed) {
        Random rnd = new Random(seed);
        long[] c = new long[partitions];
        for (int i = 0; i < messages; i++) {
            String key = rnd.nextDouble() < hotShare ? "chave-quente" : "k" + rnd.nextInt(10_000);
            c[Math.floorMod(key.hashCode(), partitions)]++;
        }
        return c;
    }

    public static Result run(long[] perPartition, int consumers, int serviceMs) {
        long[] load = new long[consumers];
        for (int p = 0; p < perPartition.length; p++) load[p % consumers] += perPartition[p];   // atribuição round-robin
        long max = 0, total = 0;
        int idle = 0;
        for (long l : load) { max = Math.max(max, l); if (l == 0) idle++; }
        for (long x : perPartition) total += x;
        long shared = (total + consumers - 1) / consumers * serviceMs;
        return new Result(consumers, max * serviceMs, idle, shared);
    }
}
