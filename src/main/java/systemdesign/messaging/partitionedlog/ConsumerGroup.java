package systemdesign.messaging.partitionedlog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Um consumer group lendo um tópico, num relógio simulado de 1 ms por passo.
 *
 * Regras do Kafka que a simulação reproduz:
 *  - Cada partição é lida por NO MÁXIMO um membro do grupo. Por isso o paralelismo de um grupo é
 *    limitado pelo número de partições: membros a mais ficam ociosos.
 *  - O grupo guarda, por partição, o offset COMMITADO: "daqui para frente ainda não foi processado".
 *    Quem assume uma partição começa dele. O que foi processado depois do último commit é processado
 *    de novo (at-least-once); o que foi commitado antes de ser processado se perde (at-most-once).
 *  - Um membro que cai só é notado depois do session timeout. Aí o grupo rebalanceia:
 *      EAGER (clássico): todos devolvem todas as partições e param até a nova atribuição.
 *      COOPERATIVE (incremental, Kafka 2.4+): só as partições que mudam de dono param.
 *  - O consumidor busca em lotes (poll de até {@code batchSize} registros) e processa um por vez.
 */
public final class ConsumerGroup {

    public enum CommitPolicy { BEFORE_PROCESSING, AFTER_PROCESSING }

    public enum RebalanceMode { EAGER, COOPERATIVE }

    /** Gera registros a cada milissegundo (pode ser nenhum). */
    @FunctionalInterface
    public interface Producer {
        void tick(long now, Topic topic);
    }

    final class Member {
        final String id;
        boolean alive = true;
        long crashedAt = -1;
        final List<Integer> partitions = new ArrayList<>();
        final Map<Integer, Long> position = new HashMap<>();      // próximo offset a buscar
        final Map<Integer, Long> processedUpTo = new HashMap<>(); // próximo offset depois do último processado
        final Deque<Record> batch = new ArrayDeque<>();
        Record current;
        long busyUntil;
        boolean hadBatch;
        int rr;
        long processed, idleMs, pausedMs;

        Member(String id) {
            this.id = id;
        }
    }

    final String name;
    final Topic topic;
    final CommitPolicy commitPolicy;
    final RebalanceMode rebalanceMode;
    final Map<Integer, Long> committed = new TreeMap<>();
    final Map<String, Member> members = new LinkedHashMap<>();
    private final Map<Integer, Long> availableAt = new HashMap<>();
    private final Random rng;
    int batchSize = 50;
    long minProcessMs = 1, maxProcessMs = 1;
    long sessionTimeoutMs = 3_000, rebalanceMs = 500;
    Producer producer = (now, t) -> { };
    long now;
    int rebalances;

    /** Quantas vezes cada registro (partição:offset) foi processado, e a ordem em que cada chave foi processada. */
    final Map<String, Integer> processedTimes = new HashMap<>();
    final Map<String, List<String>> processedOrderByKey = new HashMap<>();
    boolean trackOrder;
    final List<String> events = new ArrayList<>();

    public ConsumerGroup(String name, Topic topic, CommitPolicy commitPolicy, RebalanceMode rebalanceMode, long seed) {
        this.name = name;
        this.topic = topic;
        this.commitPolicy = commitPolicy;
        this.rebalanceMode = rebalanceMode;
        this.rng = new Random(seed);
    }

    // ---------- membros ----------

    Member join(String id) {
        Member m = new Member(id);
        members.put(id, m);
        rebalance("entra " + id);
        return m;
    }

    void crash(String id) {
        Member m = members.get(id);
        m.alive = false;
        m.crashedAt = now;
        events.add(String.format("t=%6d ms  %s CAI no meio de um lote (o grupo só vai notar depois do session timeout de %d ms)", now, id, sessionTimeoutMs));
    }

    private List<Member> alive() {
        return members.values().stream().filter(m -> m.alive).toList();
    }

    // ---------- rebalanceamento ----------

    private void rebalance(String reason) {
        rebalances++;
        List<Member> alive = alive();
        if (rebalanceMode == RebalanceMode.EAGER || rebalances == 1) {
            // todos devolvem tudo: os vivos commitam o que já processaram (onPartitionsRevoked)
            for (Member m : alive) {
                for (int p : m.partitions) committed.put(p, m.processedUpTo.getOrDefault(p, committed.getOrDefault(p, 0L)));
                dropWork(m, m.partitions);
                m.partitions.clear();
            }
            for (Member m : members.values()) if (!m.alive) m.partitions.clear();
            // range assignor: partições em ordem, faixas contíguas para os membros em ordem
            int n = topic.partitionCount(), k = alive.size();
            List<Member> sorted = alive.stream().sorted(Comparator.comparing(m -> m.id)).toList();
            for (int i = 0, p = 0; i < k; i++) {
                int count = n / k + (i < n % k ? 1 : 0);
                for (int j = 0; j < count; j++, p++) assign(sorted.get(i), p);
            }
            for (int p = 0; p < n; p++) availableAt.put(p, now + rebalanceMs);
        } else {
            // incremental: só as partições órfãs (ou as que precisam ir para um membro novo) mudam de dono
            List<Integer> orphans = new ArrayList<>();
            for (Member m : members.values()) if (!m.alive) { orphans.addAll(m.partitions); m.partitions.clear(); }
            int target = (int) Math.ceil((double) topic.partitionCount() / alive.size());
            int floor = topic.partitionCount() / alive.size();
            int deficit = alive.stream().mapToInt(m -> Math.max(0, floor - m.partitions.size())).sum() - orphans.size();
            List<Member> bySizeDesc = alive.stream().sorted(Comparator.comparingInt((Member m) -> -m.partitions.size())).toList();
            for (Member m : bySizeDesc) {
                while (m.partitions.size() > target || (deficit > 0 && m.partitions.size() > floor)) {
                    deficit--;
                    int p = m.partitions.remove(m.partitions.size() - 1);
                    committed.put(p, m.processedUpTo.getOrDefault(p, committed.getOrDefault(p, 0L)));
                    dropWork(m, List.of(p));
                    orphans.add(p);
                }
            }
            for (int p : orphans) {
                Member least = alive.stream().min(Comparator.comparingInt((Member m) -> m.partitions.size()).thenComparing(m -> m.id)).orElseThrow();
                assign(least, p);
                availableAt.put(p, now + rebalanceMs);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Member m : alive) sb.append(m.id).append("=").append(m.partitions).append(" ");
        events.add(String.format("t=%6d ms  rebalance (%s, %s): %s", now, reason, rebalanceMode == RebalanceMode.EAGER ? "eager" : "cooperative", sb.toString().trim()));
    }

    private void assign(Member m, int p) {
        m.partitions.add(p);
        long start = committed.getOrDefault(p, 0L);
        m.position.put(p, start);
        m.processedUpTo.put(p, start);
    }

    /** Descarta o que estava buscado e ainda não processado das partições {@code ps} (o próximo dono relê do commit). */
    private void dropWork(Member m, List<Integer> ps) {
        m.batch.removeIf(r -> ps.contains(r.partition()));
        if (m.current != null && ps.contains(m.current.partition())) m.current = null;
        if (m.batch.isEmpty() && m.current == null) m.hadBatch = false;
    }

    // ---------- relógio ----------

    void runUntil(long t) {
        while (now < t) step();
    }

    /** Roda até não sobrar nada para processar (ou até {@code limit}). */
    long runUntilDrained(long limit) {
        while (now < limit) {
            step();
            if (lagTotal() == 0 && alive().stream().allMatch(m -> m.current == null && m.batch.isEmpty())) return now;
        }
        return -1;
    }

    private void step() {
        now++;
        producer.tick(now, topic);
        for (Member m : members.values()) {
            if (m.alive && m.crashedAt < 0) consume(m);
        }
        for (Member m : members.values()) {
            if (!m.alive && m.crashedAt >= 0 && now - m.crashedAt >= sessionTimeoutMs) {
                m.crashedAt = Long.MIN_VALUE;   // já notado
                rebalance(m.id + " não manda heartbeat há " + sessionTimeoutMs + " ms");
            }
        }
    }

    private void consume(Member m) {
        if (m.current != null && now >= m.busyUntil) {
            Record r = m.current;
            processedTimes.merge(r.id(), 1, Integer::sum);
            if (trackOrder) processedOrderByKey.computeIfAbsent(r.key(), k -> new ArrayList<>()).add(r.value());
            m.processedUpTo.put(r.partition(), r.offset() + 1);
            m.processed++;
            m.current = null;
        }
        if (m.current != null) return;
        if (m.batch.isEmpty()) {
            if (commitPolicy == CommitPolicy.AFTER_PROCESSING && m.hadBatch) {
                for (int p : m.partitions) committed.put(p, m.processedUpTo.get(p));   // commit depois de processar o lote
                m.hadBatch = false;
            }
            poll(m);
        }
        if (!m.batch.isEmpty()) {
            m.current = m.batch.poll();
            m.busyUntil = now + minProcessMs + (maxProcessMs > minProcessMs ? rng.nextLong(maxProcessMs - minProcessMs + 1) : 0);
        } else {
            boolean waiting = m.partitions.stream().anyMatch(p -> availableAt.getOrDefault(p, 0L) > now);
            if (waiting && m.partitions.stream().allMatch(p -> availableAt.getOrDefault(p, 0L) > now)) m.pausedMs++;
            else m.idleMs++;
        }
    }

    private void poll(Member m) {
        int n = m.partitions.size();
        for (int i = 0; i < n && m.batch.size() < batchSize; i++) {
            int p = m.partitions.get((m.rr + i) % n);
            if (availableAt.getOrDefault(p, 0L) > now) continue;
            List<Record> got = topic.partition(p).read(m.position.get(p), batchSize - m.batch.size());
            if (!got.isEmpty()) m.position.put(p, got.get(got.size() - 1).offset() + 1);
            m.batch.addAll(got);
        }
        m.rr++;
        m.hadBatch = !m.batch.isEmpty();
        if (commitPolicy == CommitPolicy.BEFORE_PROCESSING && m.hadBatch) {
            for (int p : m.partitions) committed.put(p, m.position.get(p));        // commit ANTES de processar
        }
    }

    // ---------- métricas ----------

    /** Registros ainda não processados, por partição (fim do log − processado pelo dono atual, ou − commit). */
    long lag(int p) {
        long done = committed.getOrDefault(p, 0L);
        for (Member m : alive()) if (m.partitions.contains(p)) done = m.processedUpTo.getOrDefault(p, done);
        return topic.partition(p).endOffset() - done;
    }

    long lagTotal() {
        long sum = 0;
        for (int p = 0; p < topic.partitionCount(); p++) sum += lag(p);
        return sum;
    }

    long duplicates() {
        return processedTimes.values().stream().mapToLong(c -> Math.max(0, c - 1)).sum();
    }

    long neverProcessed() {
        return topic.totalRecords() - processedTimes.size();
    }
}
