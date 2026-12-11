package systemdesign.messaging.saga;

import systemdesign.messaging.saga.Services.Crash;
import systemdesign.messaging.saga.Services.Result;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Orquestrador de saga: executa os passos em ordem e, se um falhar, executa as COMPENSAÇÕES
 * dos passos já feitos, na ordem inversa.
 *
 *     T1 → T2 → T3 ✕        falhou no passo 3
 *          C2 ← C1          desfaz o 2, depois o 1
 *
 * O estado de cada saga (passo atual, se está avançando ou compensando) é gravado num LOG
 * persistente a cada passo. Se o orquestrador cair, ao voltar ele lê o log e continua de onde
 * estava. Como a queda pode acontecer depois de um passo e antes de gravar o log, o passo pode
 * ser executado duas vezes: os serviços precisam ser idempotentes.
 *
 * Regras de passo:
 *  - um passo pode ter compensação (desfazer semântico: estornar, liberar, cancelar) ou não;
 *  - o primeiro passo SEM compensação é a "transação pivô": a partir dele a saga não volta mais;
 *  - passos depois do pivô precisam ser "retentáveis": repetidos até dar certo.
 */
final class Orchestrator {

    enum Status { RUNNING, COMPENSATING, COMPLETED, ABORTED }

    /** Um passo da saga. {@code compensation} é null se o passo não pode ser desfeito. */
    record Step(String name, Function<String, Result> action, Function<String, Result> compensation) {}

    /** O que fica no log persistente (sobrevive à queda do orquestrador). */
    static final class State {
        Status status = Status.RUNNING;
        int next;                 // próximo passo a executar
        int compensating = -1;    // passo cuja compensação é a próxima
        String failedAt;
    }

    private final List<Step> steps;
    private final Map<String, State> log = new LinkedHashMap<>();
    private final Random crashRng;
    private final double crashProbability;
    private final Consumer<String> trace;
    final int pivot;              // índice do primeiro passo sem compensação (steps.size() se não houver)
    long crashes, cannotUndo;

    Orchestrator(List<Step> steps, long seed, double crashProbability, Consumer<String> trace) {
        this.steps = steps;
        this.crashRng = new Random(seed);
        this.crashProbability = crashProbability;
        this.trace = trace;
        int p = steps.size();
        for (int i = 0; i < steps.size(); i++) if (steps.get(i).compensation() == null) { p = i; break; }
        this.pivot = p;
    }

    /** Começa uma saga nova (ou continua uma existente). Pode lançar Crash. */
    Status run(String saga) {
        State s = log.computeIfAbsent(saga, k -> new State());
        while (true) {
            switch (s.status) {
                case COMPLETED, ABORTED -> { return s.status; }
                case RUNNING -> {
                    if (s.next == steps.size()) { s.status = Status.COMPLETED; trace.accept(saga + " · CONCLUÍDA"); continue; }
                    Step st = steps.get(s.next);
                    crash("antes de " + st.name());
                    Result r = execute(st, saga, s.next >= pivot);
                    crash("depois de " + st.name() + ", antes de gravar o log");
                    if (r == Result.OK) {
                        trace.accept(saga + " · " + st.name() + " OK");
                        s.next++;                                    // grava o progresso no log
                    } else {
                        trace.accept(saga + " · " + st.name() + " FALHOU → compensando");
                        s.failedAt = st.name();
                        s.status = Status.COMPENSATING;
                        s.compensating = s.next - 1;
                    }
                }
                case COMPENSATING -> {
                    if (s.compensating < 0) { s.status = Status.ABORTED; trace.accept(saga + " · ABORTADA (tudo desfeito)"); continue; }
                    Step st = steps.get(s.compensating);
                    if (st.compensation() == null) {
                        cannotUndo++;
                        trace.accept(saga + " · " + st.name() + " NÃO PODE SER DESFEITO");
                    } else {
                        crash("antes de compensar " + st.name());
                        while (st.compensation().apply(saga) != Result.OK) { /* compensação: tenta até conseguir */ }
                        crash("depois de compensar " + st.name() + ", antes de gravar o log");
                        trace.accept(saga + " · compensa " + st.name());
                    }
                    s.compensating--;
                }
            }
        }
    }

    /** Executa o passo: antes do pivô, até 3 tentativas para falha transitória; depois, até dar certo. */
    private Result execute(Step st, String saga, boolean afterPivot) {
        for (int attempt = 1; ; attempt++) {
            Result r = st.action().apply(saga);
            if (r != Result.TRANSIENT) return r;
            if (!afterPivot && attempt >= 3) return Result.FAILED;
        }
    }

    private void crash(String point) {
        if (crashProbability > 0 && crashRng.nextDouble() < crashProbability) {
            crashes++;
            throw new Crash(point);
        }
    }

    /** Depois de reiniciar: retoma todas as sagas que não terminaram. */
    void recoverAll() {
        for (String saga : log.keySet()) {
            while (true) {
                try { run(saga); break; } catch (Crash c) { /* caiu de novo: tenta de novo */ }
            }
        }
    }

    State state(String saga) { return log.get(saga); }
}
