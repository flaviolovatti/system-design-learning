package systemdesign.messaging.priorityqueue;

import java.util.ArrayDeque;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * Deficit round robin: uma fila por chave (classe ou tenant), visitadas em rodízio. A cada visita a fila
 * ganha {@code quantum} de crédito e serve mensagens enquanto o custo da próxima couber no crédito.
 * Com custo = 1 por mensagem, vira o weighted round robin por contagem; com custo = tempo de serviço,
 * a divisão é por tempo de worker, que é o que importa quando as mensagens têm tamanhos diferentes.
 */
public final class Drr implements Scheduler {

    private final ArrayDeque<Job>[] q;
    private final int[] quantum;
    private final long[] deficit;
    private final ToIntFunction<Job> key;
    private final boolean byTime;
    private final String name;
    private int cur;
    private boolean credited;
    private int size;

    @SuppressWarnings("unchecked")
    public Drr(String name, int[] quantum, ToIntFunction<Job> key, boolean byTime) {
        this.name = name;
        this.quantum = quantum.clone();
        this.key = key;
        this.byTime = byTime;
        this.deficit = new long[quantum.length];
        q = new ArrayDeque[quantum.length];
        for (int i = 0; i < q.length; i++) {
            q[i] = new ArrayDeque<>();
        }
    }

    /** Pesos por classe, contando mensagens (WRR). */
    public static Drr wrrByCount(int... weights) {
        return new Drr("pesos por contagem " + ratio(weights), weights, Job::cls, false);
    }

    /** Pesos por classe, contando tempo de serviço em ms (DRR). */
    public static Drr drrByTime(int... quantumMs) {
        return new Drr("pesos por tempo " + ratio(quantumMs), quantumMs, Job::cls, true);
    }

    /** Rodízio justo entre tenants, por tempo de serviço, com o mesmo quantum para todos. */
    public static Drr fairByTenant(int tenants, int quantumMs) {
        int[] qm = new int[tenants];
        java.util.Arrays.fill(qm, quantumMs);
        return new Drr("justa por tenant", qm, Job::tenant, true);
    }

    static String ratio(int[] w) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < w.length; i++) {
            sb.append(i == 0 ? "" : ":").append(w[i]);
        }
        return sb.toString();
    }

    private int cost(Job j) {
        return byTime ? j.cost() : 1;
    }

    @Override
    public boolean offer(Job j, long now, List<Job> evicted) {
        q[key.applyAsInt(j)].add(j);
        size++;
        return true;
    }

    @Override
    public Job poll(long now) {
        if (size == 0) {
            return null;
        }
        while (true) {
            ArrayDeque<Job> c = q[cur];
            if (c.isEmpty()) {
                deficit[cur] = 0;          // fila vazia não acumula crédito
                advance();
                continue;
            }
            if (!credited) {
                deficit[cur] += quantum[cur];
                credited = true;
            }
            int k = cost(c.peek());
            if (k <= deficit[cur]) {
                deficit[cur] -= k;
                size--;
                return c.poll();
            }
            advance();
        }
    }

    private void advance() {
        cur = (cur + 1) % q.length;
        credited = false;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public String name() {
        return name;
    }
}
