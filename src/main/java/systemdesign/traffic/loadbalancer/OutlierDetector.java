package systemdesign.traffic.loadbalancer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * HEALTH CHECK PASSIVO (outlier detection, como no Envoy).
 *
 * Em vez de mandar "pings" (health check ativo), o LB observa as respostas reais:
 * depois de N falhas SEGUIDAS, o backend é EJETADO (sai da rotação) por um tempo.
 * Quando o tempo acaba, ele volta. Se falhar de novo, a próxima ejeção dura o dobro.
 *
 *    saudável ──(N falhas seguidas)──► ejetado por base × 2^(k−1) ──(tempo acabou)──► saudável
 *
 * Proteção essencial: nunca ejetar mais que {@code maxEjectionPercent} do pool. Se metade
 * dos backends "falha" ao mesmo tempo, o problema provavelmente é outro (banco fora,
 * deploy ruim, rede), e ejetar todos transformaria uma degradação em indisponibilidade total.
 *
 * O ideal é combinar com health check ATIVO (ver docs): o passivo reage em milissegundos
 * ao tráfego real; o ativo detecta problemas em backends que estão sem tráfego.
 */
public final class OutlierDetector {

    private static final class State {
        int consecutiveFailures;
        int ejections;          // quantas vezes já foi ejetado (para o backoff exponencial)
        long ejectedUntil = -1;
    }

    private final LongSupplier nowMillis;
    private final int failureThreshold;
    private final long baseEjectionMillis;
    private final double maxEjectionPercent;
    private final Consumer<String> events;
    private final Map<String, State> states = new HashMap<>();

    public OutlierDetector(LongSupplier nowMillis, int failureThreshold, long baseEjectionMillis,
                           double maxEjectionPercent, Consumer<String> events) {
        this.nowMillis = nowMillis;
        this.failureThreshold = failureThreshold;
        this.baseEjectionMillis = baseEjectionMillis;
        this.maxEjectionPercent = maxEjectionPercent;
        this.events = events;
    }

    /** Backends que podem receber tráfego agora. Também readmite quem cumpriu a ejeção. */
    public synchronized List<Backend> available(List<Backend> all) {
        long now = nowMillis.getAsLong();
        List<Backend> healthy = new ArrayList<>(all.size());
        for (Backend b : all) {
            State s = state(b);
            if (s.ejectedUntil >= 0 && now >= s.ejectedUntil) {
                s.ejectedUntil = -1;
                events.accept(String.format("t=%,6d ms  %s volta para a rotação", now, b));
            }
            if (s.ejectedUntil < 0) healthy.add(b);
        }
        return healthy.isEmpty() ? all : healthy;   // nunca deixa o LB sem opção
    }

    /** Registra o resultado de uma requisição. */
    public synchronized void record(Backend b, boolean success, int poolSize) {
        State s = state(b);
        if (success) {
            s.consecutiveFailures = 0;
            return;
        }
        if (s.ejectedUntil >= 0) return;                     // já está fora
        if (++s.consecutiveFailures < failureThreshold) return;

        long ejectedNow = states.values().stream().filter(x -> x.ejectedUntil >= 0).count();
        long maxEjected = Math.max(1, (long) Math.floor(poolSize * maxEjectionPercent));
        long now = nowMillis.getAsLong();
        if (ejectedNow >= maxEjected) {
            events.accept(String.format("t=%,6d ms  %s deveria sair, mas o limite de ejeção (%d) foi atingido", now, b, maxEjected));
            return;
        }
        s.ejections++;
        long duration = baseEjectionMillis << Math.min(s.ejections - 1, 5);   // 1×, 2×, 4× … até 32×
        s.ejectedUntil = now + duration;
        s.consecutiveFailures = 0;
        events.accept(String.format("t=%,6d ms  %s EJETADO por %,d ms (%dª ejeção, %d falhas seguidas)",
                now, b, duration, s.ejections, failureThreshold));
    }

    private State state(Backend b) {
        return states.computeIfAbsent(b.id(), k -> new State());
    }
}
