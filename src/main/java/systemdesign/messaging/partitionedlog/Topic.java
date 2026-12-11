package systemdesign.messaging.partitionedlog;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Tópico: N partições independentes. É a unidade que o produtor e o consumidor enxergam.
 *
 * Para onde vai um registro:
 *  - COM chave: partição = hash(chave) mod N. A mesma chave cai sempre na mesma partição, então os
 *    eventos de um mesmo pedido ficam em ordem. É a única ordem que existe: entre partições, não há.
 *  - SEM chave: o produtor espalha (aqui, round-robin). Distribui bem a carga e perde qualquer ordem.
 *
 * Por isso o número de partições é difícil de mudar: com N diferente, hash(chave) mod N muda, e uma
 * chave passa a cair em outra partição (os eventos antigos dela ficam na partição velha).
 */
public final class Topic {

    final String name;
    final List<Partition> partitions = new ArrayList<>();
    private int roundRobin;

    Topic(String name, int partitionCount) {
        this.name = name;
        for (int i = 0; i < partitionCount; i++) partitions.add(new Partition(i));
    }

    Record produce(String key, String value, long now) {
        return partitions.get(partitionFor(key)).append(key, value, now);
    }

    int partitionFor(String key) {
        if (key == null) return Math.floorMod(roundRobin++, partitions.size());
        return toPositive(murmur2(key.getBytes(StandardCharsets.UTF_8))) % partitions.size();
    }

    Partition partition(int i) {
        return partitions.get(i);
    }

    int partitionCount() {
        return partitions.size();
    }

    long totalRecords() {
        return partitions.stream().mapToLong(Partition::size).sum();
    }

    /** MurmurHash2 de 32 bits, a família de hash que o particionador padrão do Kafka usa para chaves. */
    @SuppressWarnings("fallthrough")   // os bytes que sobram no fim entram em cascata, como no algoritmo original
    static int murmur2(byte[] data) {
        int length = data.length;
        int m = 0x5bd1e995, r = 24;
        int h = 0x9747b28c ^ length;
        for (int i = 0; i < length / 4; i++) {
            int i4 = i * 4;
            int k = (data[i4] & 0xff) + ((data[i4 + 1] & 0xff) << 8) + ((data[i4 + 2] & 0xff) << 16) + ((data[i4 + 3] & 0xff) << 24);
            k *= m;
            k ^= k >>> r;
            k *= m;
            h *= m;
            h ^= k;
        }
        int tail = length & ~3;
        switch (length % 4) {
            case 3: h ^= (data[tail + 2] & 0xff) << 16;
            case 2: h ^= (data[tail + 1] & 0xff) << 8;
            case 1:
                h ^= data[tail] & 0xff;
                h *= m;
            default:
        }
        h ^= h >>> 13;
        h *= m;
        h ^= h >>> 15;
        return h;
    }

    static int toPositive(int n) {
        return n & 0x7fffffff;
    }
}
