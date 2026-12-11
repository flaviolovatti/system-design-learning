package systemdesign.casestudies.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * O que de fato aconteceu: cada disparo esperado é identificado por (job, horário agendado).
 *
 *  - execuções: quantas vezes o código do job rodou para aquele disparo;
 *  - efeitos: quantas vezes o efeito colateral (cobrar a fatura, mandar o lembrete) foi aplicado.
 *    Com idempotência, o efeito grava a chave "job@horário" e uma segunda tentativa vira no-op:
 *    é o "exatamente uma vez" possível na prática, at-least-once + deduplicação (exemplo 14).
 */
final class Runs {

    final boolean idempotent;
    private final Set<String> expected = new HashSet<>();
    private final Map<String, Integer> executions = new HashMap<>();
    private final Map<String, Integer> effects = new HashMap<>();
    private final Set<String> applied = new HashSet<>();
    private final List<Long> lateness = new ArrayList<>();
    private final List<Long> effectLateness = new ArrayList<>();
    long wastedWorkMs;

    Runs(boolean idempotent) {
        this.idempotent = idempotent;
    }

    static String key(int job, long scheduledAt) {
        return job + "@" + scheduledAt;
    }

    void expect(int job, long scheduledAt) {
        expected.add(key(job, scheduledAt));
    }

    /** O job começou a rodar para este disparo. */
    void started(int job, long scheduledAt, long now) {
        String k = key(job, scheduledAt);
        int n = executions.merge(k, 1, Integer::sum);
        if (n == 1) lateness.add(now - scheduledAt);
    }

    /** O job terminou e tenta aplicar o efeito. Devolve false se a idempotência barrou (já aplicado). */
    boolean applyEffect(int job, long scheduledAt, long now) {
        String k = key(job, scheduledAt);
        if (idempotent && !applied.add(k)) return false;
        applied.add(k);
        if (effects.merge(k, 1, Integer::sum) == 1) effectLateness.add(now - scheduledAt);
        return true;
    }

    long expectedCount() {
        return expected.size();
    }

    long totalExecutions() {
        return executions.values().stream().mapToLong(Integer::longValue).sum();
    }

    /** Disparos que rodaram mais de uma vez (execuções). */
    long duplicateExecutions() {
        return executions.values().stream().mapToLong(n -> Math.max(0, n - 1)).sum();
    }

    /** Efeitos aplicados além do primeiro: a fatura cobrada duas vezes. */
    long duplicateEffects() {
        return effects.values().stream().mapToLong(n -> Math.max(0, n - 1)).sum();
    }

    /** Disparos esperados que nunca tiveram o efeito aplicado. */
    long lost() {
        return expected.stream().filter(k -> !effects.containsKey(k)).count();
    }

    /** Atraso até o job começar (primeira execução). */
    long latenessPercentile(double p) {
        return percentile(lateness, p);
    }

    /** Atraso até o efeito acontecer de fato (primeira aplicação): o que o usuário sente. */
    long effectLatenessPercentile(double p) {
        return percentile(effectLateness, p);
    }

    private static long percentile(List<Long> values, double p) {
        if (values.isEmpty()) return 0;
        List<Long> s = new ArrayList<>(values);
        Collections.sort(s);
        return s.get((int) Math.min(s.size() - 1, Math.floor(p * s.size())));
    }
}
