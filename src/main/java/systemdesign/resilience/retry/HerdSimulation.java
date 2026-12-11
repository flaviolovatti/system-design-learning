package systemdesign.resilience.retry;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * EFEITO MANADA (thundering herd) com retries.
 *
 * 1.000 clientes mandam uma requisição em t=0. O servidor está fora até t=1 s e, depois,
 * aguenta 20 requisições a cada 100 ms (200 req/s). Acima disso, responde 503 na hora.
 * Cada cliente tenta até {@code MAX_ATTEMPTS} vezes, esperando segundo a estratégia de backoff.
 *
 * O que medimos:
 *  - quantos clientes conseguiram, e quando (o último define quando o sistema "se recuperou");
 *  - o trabalho total (tentativas) — cada tentativa recusada também custa CPU e rede;
 *  - o pico de tentativas numa janela de 100 ms depois que o servidor volta — o tamanho da onda.
 */
final class HerdSimulation {

    static final int CLIENTS = 1000, MAX_ATTEMPTS = 12, CAPACITY_PER_100MS = 20;
    static final long OUTAGE_MS = 1000;

    record Result(String name, int succeeded, long totalAttempts, long peakPer100ms, long p50Ms, long lastMs) {}

    private record Attempt(double t, int client, int n, Duration prev) implements Comparable<Attempt> {
        public int compareTo(Attempt o) {
            return Double.compare(t, o.t);
        }
    }

    static Result run(String name, Backoff backoff) {
        PriorityQueue<Attempt> queue = new PriorityQueue<>();
        for (int c = 0; c < CLIENTS; c++) queue.add(new Attempt(0, c, 1, Duration.ZERO));

        Map<Long, Integer> accepted = new HashMap<>(), arrivals = new HashMap<>();
        long[] doneAt = new long[CLIENTS];
        Arrays.fill(doneAt, -1);
        long total = 0;

        while (!queue.isEmpty()) {
            Attempt a = queue.poll();
            total++;
            long window = (long) (a.t() / 100);
            arrivals.merge(window, 1, Integer::sum);
            boolean ok = a.t() >= OUTAGE_MS && accepted.getOrDefault(window, 0) < CAPACITY_PER_100MS;
            if (ok) {
                accepted.merge(window, 1, Integer::sum);
                doneAt[a.client()] = (long) a.t();
            } else if (a.n() < MAX_ATTEMPTS) {
                Duration d = backoff.next(a.n(), a.prev());
                queue.add(new Attempt(a.t() + d.toMillis(), a.client(), a.n() + 1, d));
            }
        }

        long[] done = Arrays.stream(doneAt).filter(x -> x >= 0).sorted().toArray();
        // Pico só depois que o servidor volta: é a onda que pode derrubá-lo de novo.
        long peak = arrivals.entrySet().stream().filter(en -> en.getKey() >= OUTAGE_MS / 100)
                .mapToLong(en -> en.getValue()).max().orElse(0);
        return new Result(name, done.length, total, peak,
                done.length == 0 ? -1 : done[done.length / 2], done.length == 0 ? -1 : done[done.length - 1]);
    }
}
