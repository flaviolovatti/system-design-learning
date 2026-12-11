package systemdesign.ratelimiting.leakybucket;

import systemdesign.ratelimiting.common.Clock;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * LEAKY BUCKET COMO FILA (shaper / traffic shaping).
 *
 * Aqui o balde é uma FILA de tamanho limitado e o furo é um "despachante" que libera
 * exatamente 1 requisição a cada (1 / taxa) segundos para o backend:
 *
 *   chegada irregular ──► [ fila: até N esperando ] ──► saída constante: 1 a cada 500 ms
 *                              │
 *                              └── fila cheia ► 429
 *
 * Diferença essencial para o meter: o excesso não é rejeitado de cara, ele ESPERA.
 * O backend vê um fluxo perfeitamente regular, e o preço é latência para o cliente.
 *
 * Implementação por agendamento virtual (mesma ideia do limit_req do NGINX):
 * em vez de uma thread por balde puxando da fila, calculamos na chegada QUANDO a
 * requisição vai sair:
 *
 *      saída = max(agora, saídaAnterior + intervalo)
 *
 * e quem chamou agenda o encaminhamento para esse instante (ver {@link ShapingGateway}).
 * A fila guarda só os instantes de saída de quem ainda está esperando.
 */
public final class LeakyBucketQueue {

    /**
     * @param accepted entrou na fila (ou saiu direto)?
     * @param delay    quanto tempo vai esperar antes de ir ao backend
     * @param waiting  quantas requisições estão esperando na fila agora, contando esta
     */
    public record Admission(boolean accepted, Duration delay, int waiting) {}

    private static final class State {
        final Deque<Long> pendingDepartures = new ArrayDeque<>();   // em ordem crescente
        long lastDepartureNanos;
        boolean hasDeparted;
    }

    private final int queueCapacity;
    private final long intervalNanos;
    private final Clock clock;
    private final ConcurrentMap<String, State> states = new ConcurrentHashMap<>();

    public LeakyBucketQueue(int queueCapacity, double leakPerSecond, Clock clock) {
        if (queueCapacity < 0 || leakPerSecond <= 0) throw new IllegalArgumentException("parâmetros inválidos");
        this.queueCapacity = queueCapacity;
        this.intervalNanos = Math.round(1_000_000_000.0 / leakPerSecond);
        this.clock = clock;
    }

    public Admission offer(String key) {
        State s = states.computeIfAbsent(key, k -> new State());
        synchronized (s) {
            long now = clock.nanoTime();

            // passo 1: quem já tinha horário de saída no passado já foi para o backend
            while (!s.pendingDepartures.isEmpty() && s.pendingDepartures.peekFirst() <= now) {
                s.pendingDepartures.pollFirst();
            }

            // passo 2: o próximo a sair só pode ir 1 intervalo depois do anterior
            long departure = s.hasDeparted ? Math.max(now, s.lastDepartureNanos + intervalNanos) : now;
            boolean mustWait = departure > now;

            // passo 3b: precisa esperar e a fila está cheia → transborda
            if (mustWait && s.pendingDepartures.size() >= queueCapacity) {
                return new Admission(false, Duration.ZERO, s.pendingDepartures.size());
            }

            // passo 3a: entra na fila (ou sai direto se o despachante está livre)
            s.lastDepartureNanos = departure;
            s.hasDeparted = true;
            if (mustWait) s.pendingDepartures.addLast(departure);
            return new Admission(true, Duration.ofNanos(departure - now), s.pendingDepartures.size());
        }
    }

    public int queueCapacity() {
        return queueCapacity;
    }
}
