package systemdesign.messaging.durableexecution;

import systemdesign.messaging.durableexecution.Event.Kind;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A API que o código do workflow usa. Cada chamada (atividade, timer, marcador) vira um comando com um
 * índice. Se o histórico já tem o comando desse índice, é replay: confere que é o mesmo comando e devolve o
 * resultado gravado, sem executar nada. Se não tem, é código novo: grava o comando e suspende a execução
 * até o resultado chegar (o worker não fica bloqueado; a próxima tarefa reexecuta o código desde o início).
 */
public final class WorkflowContext {

    /** Valor que {@link #getVersion} devolve para execuções que começaram antes da mudança. */
    public static final int DEFAULT_VERSION = -1;

    private final Engine engine;
    private final Engine.Run run;
    private final History h;
    private int next;
    private long seenTime;
    private final Map<String, Integer> signalsTaken = new HashMap<>();
    int replayed;
    String status = "";

    WorkflowContext(Engine engine, Engine.Run run) {
        this.engine = engine;
        this.run = run;
        this.h = run.history;
        this.seenTime = h.events().get(0).time();
    }

    public String workflowId() {
        return run.workflowId;
    }

    /** Chama uma atividade e devolve o resultado; lança {@link ActivityFailure} se ela falhou de vez. */
    public String activity(String name, String input, ActivityOptions o) {
        int c = next++;
        Event cmd = h.command(c);
        if (cmd == null) {
            h.append(Kind.ACTIVITY_SCHEDULED, c, name, input, engine.now);
            engine.schedule(run, c, name, input, o);
            throw Suspend.INSTANCE;
        }
        expect(cmd, Kind.ACTIVITY_SCHEDULED, name);
        replayed++;
        Event r = h.resultOf(c);
        if (r == null) throw Suspend.INSTANCE;
        seenTime = r.time();
        if (r.kind() == Kind.ACTIVITY_COMPLETED) return r.data();
        throw new ActivityFailure(name, r.kind() == Kind.ACTIVITY_TIMED_OUT ? "Timeout " + r.name() : r.name(), r.data());
    }

    /** Timer durável: nenhuma thread fica parada; o servidor guarda o instante e acorda o workflow. */
    public void sleep(String name, long ms) {
        int c = next++;
        Event cmd = h.command(c);
        if (cmd == null) {
            long at = engine.now + ms;
            h.append(Kind.TIMER_STARTED, c, name, Long.toString(at), engine.now);
            engine.addTimer(run, c, at);
            throw Suspend.INSTANCE;
        }
        expect(cmd, Kind.TIMER_STARTED, name);
        replayed++;
        Event r = h.resultOf(c);
        if (r == null) throw Suspend.INSTANCE;
        seenTime = r.time();
    }

    /**
     * Espera o próximo sinal {@code name} por até {@code timeoutMs}. Devolve o conteúdo do sinal ou null se o
     * prazo venceu primeiro. Quem chegou antes é decidido pela ordem no histórico, então o replay concorda.
     */
    public String awaitSignal(String name, long timeoutMs) {
        int c = next++;
        Event cmd = h.command(c);
        if (cmd == null) {
            long at = engine.now + timeoutMs;
            cmd = h.append(Kind.TIMER_STARTED, c, "prazo:" + name, Long.toString(at), engine.now);
            engine.addTimer(run, c, at);
        } else {
            expect(cmd, Kind.TIMER_STARTED, "prazo:" + name);
            replayed++;
        }
        Event fired = null;
        for (Event e : h.events()) if (e.kind() == Kind.TIMER_FIRED && e.cmd() == c) fired = e;
        int skip = signalsTaken.getOrDefault(name, 0);
        for (Event e : h.events()) {
            if (fired != null && e.seq() > fired.seq()) break;
            if (e.kind() == Kind.SIGNAL_RECEIVED && e.name().equals(name) && skip-- == 0) {
                signalsTaken.merge(name, 1, Integer::sum);
                seenTime = e.time();
                if (fired == null && !h.has(Kind.TIMER_CANCELED, c)) {
                    h.append(Kind.TIMER_CANCELED, c, "prazo:" + name, "", engine.now);
                    engine.cancelTimer(run, c);
                }
                return e.data();
            }
        }
        if (fired != null) {
            seenTime = fired.time();
            return null;
        }
        throw Suspend.INSTANCE;
    }

    /** Valor não determinístico gravado no histórico: no replay, volta o mesmo valor. */
    public String sideEffect(String name, Supplier<String> f) {
        int c = next++;
        Event cmd = h.command(c);
        if (cmd == null) return h.append(Kind.MARKER_RECORDED, c, name, f.get(), engine.now).data();
        expect(cmd, Kind.MARKER_RECORDED, name);
        replayed++;
        return cmd.data();
    }

    /** Número "aleatório" seguro para workflow: gravado como marcador. */
    public int random(int bound) {
        return Integer.parseInt(sideEffect("random", () -> Integer.toString(engine.unsafeRandom(bound))));
    }

    /** Relógio seguro: o instante do último evento que o código já consumiu, igual no replay. */
    public long now() {
        return seenTime;
    }

    /**
     * Versionamento de código com execuções em voo. Execuções que já passaram deste ponto sem marcador
     * recebem {@link #DEFAULT_VERSION} e seguem o caminho antigo; as demais gravam {@code max}.
     */
    public int getVersion(String changeId, int max) {
        Event cmd = h.command(next);
        String name = "versao:" + changeId;
        if (cmd != null && cmd.kind() == Kind.MARKER_RECORDED && cmd.name().equals(name)) {
            next++;
            replayed++;
            return Integer.parseInt(cmd.data());
        }
        if (cmd != null) return DEFAULT_VERSION;
        next++;
        h.append(Kind.MARKER_RECORDED, next - 1, name, Integer.toString(max), engine.now);
        return max;
    }

    /** Estado legível por query: o workflow atualiza, a query lê sem gravar nada no histórico. */
    public void setStatus(String s) {
        status = s;
    }

    /** Encerra este run e começa outro com o mesmo workflowId, histórico vazio e a entrada dada. */
    public void continueAsNew(String input) {
        throw new ContinueAsNew(input);
    }

    // ---------- leitura insegura: existem só para mostrar o que quebra no replay ----------

    /** Relógio do worker na hora da execução (como System.currentTimeMillis()). Proibido no workflow. */
    public long unsafeWallClock() {
        return engine.now;
    }

    /** Aleatório do worker (como new Random()). Proibido no workflow. */
    public int unsafeRandom(int bound) {
        return engine.unsafeRandom(bound);
    }

    int commandsUsed() {
        return next;
    }

    private void expect(Event cmd, Kind kind, String name) {
        if (cmd.kind() != kind || !cmd.name().equals(name))
            throw new NonDeterminism(String.format("comando %d: o histórico tem %s %s, o código pediu %s %s",
                    cmd.cmd(), cmd.kind(), cmd.name(), kind, name));
    }

    // ---------- sinais de controle ----------

    /** O código chegou a um ponto que ainda não tem resultado: a tarefa termina aqui. */
    static final class Suspend extends RuntimeException {
        static final Suspend INSTANCE = new Suspend();

        private Suspend() {
            super(null, null, false, false);
        }
    }

    /** O código, reexecutado, pediu algo diferente do que o histórico registra. */
    public static final class NonDeterminism extends RuntimeException {
        NonDeterminism(String m) {
            super(m, null, false, false);
        }
    }

    /** A atividade falhou de vez (erro não repetível, tentativas esgotadas ou timeout). */
    public static final class ActivityFailure extends RuntimeException {
        public final String activity;
        public final String type;

        ActivityFailure(String activity, String type, String message) {
            super(message, null, false, false);
            this.activity = activity;
            this.type = type;
        }
    }

    static final class ContinueAsNew extends RuntimeException {
        final String input;

        ContinueAsNew(String input) {
            super(null, null, false, false);
            this.input = input;
        }
    }
}
