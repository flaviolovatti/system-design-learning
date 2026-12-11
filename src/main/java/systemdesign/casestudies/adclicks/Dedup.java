package systemdesign.casestudies.adclicks;

import systemdesign.storage.bloomfilter.BloomFilter;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deduplicação por click_id antes de contar.
 *
 *  - nenhuma: conta cada evento que chega (retentativas viram cliques cobrados);
 *  - conjunto exato com janela: lembra os ids vistos nos últimos {@code windowMs} (por tempo de chegada);
 *  - Bloom filter em duas gerações: a atual e a anterior, trocadas a cada meia janela. Usa ~1 byte por id,
 *    mas um falso positivo descarta um clique legítimo (cobrança a menos).
 */
final class Dedup {

    /** Premissa declarada: um id num HashSet da JVM custa ~80 bytes (Long + entrada + parte da tabela). */
    static final int BYTES_PER_ID = 80;

    record Result(long accepted, long duplicatesCounted, long legitDropped, long peakIds, long memoryBytes) {
    }

    private Dedup() {
    }

    static long distinct(List<Click> clicks) {
        Set<Long> ids = new HashSet<>();
        for (Click c : clicks) ids.add(c.id());
        return ids.size();
    }

    static Result none(List<Click> clicks) {
        long dups = clicks.stream().filter(Click::duplicate).count();
        return new Result(clicks.size(), dups, 0, 0, 0);
    }

    static Result exactWindow(List<Click> clicks, long windowMs) {
        Map<Long, Long> lastSeen = new HashMap<>();
        ArrayDeque<long[]> order = new ArrayDeque<>();
        long accepted = 0, dupCounted = 0, peak = 0;
        for (Click c : clicks) {
            long now = c.arriveMs();
            while (!order.isEmpty() && order.peekFirst()[1] < now - windowMs) {
                long[] old = order.pollFirst();
                Long seen = lastSeen.get(old[0]);
                if (seen != null && seen == old[1]) lastSeen.remove(old[0]);
            }
            if (lastSeen.containsKey(c.id())) continue;
            accepted++;
            if (c.duplicate()) dupCounted++;
            lastSeen.put(c.id(), now);
            order.addLast(new long[]{c.id(), now});
            peak = Math.max(peak, lastSeen.size());
        }
        return new Result(accepted, dupCounted, 0, peak, peak * BYTES_PER_ID);
    }

    static Result bloom(List<Click> clicks, long windowMs, double fpp) {
        long half = windowMs / 2;
        int perHalf = (int) (Workload.BASE_RATE + Workload.VIRAL_RATE + 50) * (int) (half / 1000) + 1;
        BloomFilter current = BloomFilter.forCapacity(perHalf, fpp), previous = BloomFilter.forCapacity(perHalf, fpp);
        long generationEnd = half;
        long accepted = 0, dupCounted = 0, dropped = 0;
        Set<Long> firstSeen = new HashSet<>();
        for (Click c : clicks) {
            while (c.arriveMs() >= generationEnd) {
                previous = current;
                current = BloomFilter.forCapacity(perHalf, fpp);
                generationEnd += half;
            }
            String key = Long.toString(c.id());
            boolean seen = current.mightContain(key) || previous.mightContain(key);
            boolean reallyNew = firstSeen.add(c.id());
            if (seen) {
                if (reallyNew) dropped++;          // falso positivo: clique legítimo descartado
                continue;
            }
            accepted++;
            if (c.duplicate()) dupCounted++;
            current.add(key);
        }
        return new Result(accepted, dupCounted, dropped, 0, current.sizeInBytes() + previous.sizeInBytes());
    }
}
