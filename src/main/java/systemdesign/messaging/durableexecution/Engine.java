package systemdesign.messaging.durableexecution;

import systemdesign.messaging.durableexecution.Event.Kind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Motor de execução durável em memória, num thread só e com relógio simulado. Faz o papel do servidor
 * (guarda históricos, filas de tarefas e timers) e dos workers (executa tarefas de workflow, que reexecutam o
 * código sobre o histórico, e tarefas de atividade, com retry e timeouts). Nada aqui é aleatório.
 */
public final class Engine {

    /** Uma execução ("run") de um workflow. Continue-as-new fecha um run e abre outro com o mesmo id. */
    public static final class Run {
        final String workflowId;
        final int runNo;
        final String type;
        final String input;
        final History history = new History();
        String status = "RUNNING";
        String result;
        String lastStatus = "";

        Run(String workflowId, int runNo, String type, String input) {
            this.workflowId = workflowId;
            this.runNo = runNo;
            this.type = type;
            this.input = input;
        }

        public History history() { return history; }

        public String status() { return status; }

        public String result() { return result; }

        public int runNo() { return runNo; }
    }

    private record ActTask(Run run, int cmd, String name, String input, ActivityOptions o, long scheduledAt) { }

    private record Timer(long at, long order, Run run, int cmd, ActTask parked) { }

    long now;
    private long timerOrder;
    private long rnd = 12345;
    private final Map<String, Workflow> code = new HashMap<>();
    private final Map<String, Activity> activities = new HashMap<>();
    private final Map<String, Run> runs = new LinkedHashMap<>();
    private final Deque<Run> workflowTasks = new ArrayDeque<>();
    private final Deque<ActTask> activityTasks = new ArrayDeque<>();
    private final PriorityQueue<Timer> timers = new PriorityQueue<>((a, b) -> a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.order, b.order));
    private final Set<String> canceled = new HashSet<>();
    private final Set<String> queuesWithoutWorkers = new HashSet<>();
    private final List<ActTask> parked = new ArrayList<>();

    // métricas
    public final Map<String, Integer> executions = new LinkedHashMap<>();
    public int workflowTaskCount;
    public int replayedCommands;
    public final List<String> attemptsLog = new ArrayList<>();
    public final List<String> errors = new ArrayList<>();
    public final List<Integer> historySizesAtClose = new ArrayList<>();

    public long now() {
        return now;
    }

    public void deploy(String type, Workflow w) {
        code.put(type, w);
    }

    public void activity(String name, Activity a) {
        activities.put(name, a);
    }

    public void start(String workflowId, String type, String input) {
        Run r = new Run(workflowId, 1, type, input);
        r.history.append(Kind.WORKFLOW_STARTED, -1, type, input, now);
        runs.put(workflowId, r);
        workflowTasks.add(r);
    }

    public Run run(String workflowId) {
        return runs.get(workflowId);
    }

    public void signal(String workflowId, String name, String data) {
        Run r = runs.get(workflowId);
        r.history.append(Kind.SIGNAL_RECEIVED, -1, name, data, now);
        if (!workflowTasks.contains(r)) workflowTasks.add(r);
    }

    /** Query: reexecuta o código sobre o histórico só para ler o estado; não grava nada. */
    public String query(String workflowId) {
        Run r = runs.get(workflowId);
        int before = r.history.size();
        WorkflowContext ctx = new WorkflowContext(this, r);
        QueryHistoryGuard.run(() -> code.get(r.type).run(ctx, r.input));
        if (r.history.size() != before) throw new IllegalStateException("query gravou no histórico");
        return ctx.status;
    }

    /** Fila sem nenhum worker escutando: as tarefas ficam paradas até {@link #startWorkers}. */
    public void stopWorkers(String queue) {
        queuesWithoutWorkers.add(queue);
    }

    public void startWorkers(String queue) {
        queuesWithoutWorkers.remove(queue);
        for (ActTask t : new ArrayList<>(parked)) if (t.o.queue().equals(queue)) {
            parked.remove(t);
            activityTasks.add(t);
        }
    }

    /** Processa tarefas e timers até o relógio passar de {@code t} ou não haver mais nada. */
    public void runUntil(long t) {
        while (step(t)) { }
        if (t != Long.MAX_VALUE) now = Math.max(now, t);
    }

    public void runUntilIdle() {
        runUntil(Long.MAX_VALUE);
    }

    /** Processa no máximo {@code n} passos (tarefas ou timers); devolve quantos processou. */
    public int runSteps(int n) {
        int i = 0;
        while (i < n && step(Long.MAX_VALUE)) i++;
        return i;
    }

    private boolean step(long limit) {
        if (!workflowTasks.isEmpty()) {
            workflowTask(workflowTasks.poll());
            return true;
        }
        if (!activityTasks.isEmpty()) {
            activityTask(activityTasks.poll());
            return true;
        }
        Timer tm = timers.peek();
        if (tm == null || tm.at > limit) return false;
        timers.poll();
        now = Math.max(now, tm.at);
        if (tm.parked != null) {
            if (parked.remove(tm.parked)) {
                tm.run.history.append(Kind.ACTIVITY_TIMED_OUT, tm.cmd, "SCHEDULE_TO_START", "ninguém pegou a tarefa na fila " + tm.parked.o.queue(), now);
                wake(tm.run);
            }
        } else if (!canceled.contains(key(tm.run, tm.cmd))) {
            tm.run.history.append(Kind.TIMER_FIRED, tm.cmd, "", "", now);
            wake(tm.run);
        }
        return true;
    }

    private void wake(Run r) {
        if (!workflowTasks.contains(r)) workflowTasks.add(r);
    }

    private static String key(Run r, int cmd) {
        return r.workflowId + "#" + r.runNo + "#" + cmd;
    }

    void schedule(Run r, int cmd, String name, String input, ActivityOptions o) {
        ActTask t = new ActTask(r, cmd, name, input, o, now);
        if (queuesWithoutWorkers.contains(o.queue())) {
            parked.add(t);
            if (o.scheduleToStartMs() > 0) timers.add(new Timer(now + o.scheduleToStartMs(), timerOrder++, r, cmd, t));
        } else {
            activityTasks.add(t);
        }
    }

    void addTimer(Run r, int cmd, long at) {
        timers.add(new Timer(at, timerOrder++, r, cmd, null));
    }

    void cancelTimer(Run r, int cmd) {
        canceled.add(key(r, cmd));
    }

    /** Fonte não determinística simulada (como new Random()): cada chamada dá um valor diferente. */
    int unsafeRandom(int bound) {
        rnd = (rnd * 1103515245 + 12345) & 0x7fffffffL;
        return (int) ((rnd >> 8) % bound);
    }

    private void workflowTask(Run r) {
        if (!r.status.equals("RUNNING")) return;
        workflowTaskCount++;
        WorkflowContext ctx = new WorkflowContext(this, r);
        try {
            String res = code.get(r.type).run(ctx, r.input);
            if (ctx.commandsUsed() < r.history.commandCount())
                throw new WorkflowContext.NonDeterminism("o código terminou, mas o histórico tem mais comandos");
            r.history.append(Kind.WORKFLOW_COMPLETED, -1, "", res, now);
            r.status = "COMPLETED";
            r.result = res;
            historySizesAtClose.add(r.history.size());
        } catch (WorkflowContext.Suspend s) {
            // esperando resultado: a próxima tarefa reexecuta o código
        } catch (WorkflowContext.ContinueAsNew c) {
            r.history.append(Kind.CONTINUED_AS_NEW, -1, "", c.input, now);
            r.status = "CONTINUED_AS_NEW";
            historySizesAtClose.add(r.history.size());
            Run n = new Run(r.workflowId, r.runNo + 1, r.type, c.input);
            n.history.append(Kind.WORKFLOW_STARTED, -1, r.type, c.input, now);
            runs.put(r.workflowId, n);
            workflowTasks.add(n);
        } catch (WorkflowContext.NonDeterminism e) {
            r.status = "BLOCKED";
            errors.add(r.workflowId + " em " + Fmt.t(now) + ": " + e.getMessage());
        } catch (WorkflowContext.ActivityFailure f) {
            r.history.append(Kind.WORKFLOW_FAILED, -1, f.activity, f.type + ": " + f.getMessage(), now);
            r.status = "FAILED";
            r.result = f.type;
        }
        replayedCommands += ctx.replayed;
        r.lastStatus = ctx.status;
    }

    private void activityTask(ActTask t) {
        Activity a = activities.get(t.name);
        String hb = null;
        for (int attempt = 1; ; attempt++) {
            executions.merge(t.name, 1, Integer::sum);
            Activity.Call call = new Activity.Call(t.input, attempt, t.run.workflowId + "/" + t.cmd, hb);
            long start = now;
            String result = null, errType = null, errMsg = null;
            boolean timedOut = false;
            String timeoutKind = "";
            try {
                result = a.execute(call);
                long gap = Math.max(call.maxHeartbeatGapMs, call.elapsedMs - call.lastHeartbeatAtMs);
                if (t.o.heartbeatMs() > 0 && gap > t.o.heartbeatMs()) {
                    timedOut = true;
                    timeoutKind = "HEARTBEAT";
                    now = start + call.lastHeartbeatAtMs + t.o.heartbeatMs();
                } else if (t.o.startToCloseMs() > 0 && call.elapsedMs > t.o.startToCloseMs()) {
                    timedOut = true;
                    timeoutKind = "START_TO_CLOSE";
                    now = start + t.o.startToCloseMs();
                } else {
                    now = start + call.elapsedMs;
                }
            } catch (Activity.WorkerCrash c) {
                // ninguém avisa: o servidor só percebe quando o prazo mais curto vence
                timedOut = true;
                long byClose = t.o.startToCloseMs() > 0 ? start + t.o.startToCloseMs() : Long.MAX_VALUE;
                long byBeat = t.o.heartbeatMs() > 0 ? start + call.lastHeartbeatAtMs + t.o.heartbeatMs() : Long.MAX_VALUE;
                timeoutKind = byBeat < byClose ? "HEARTBEAT" : "START_TO_CLOSE";
                now = Math.min(byBeat, byClose);
            } catch (Activity.Error e) {
                now = start + call.elapsedMs;
                errType = e.type;
                errMsg = e.getMessage();
            }
            if (call.heartbeatDetails != null) hb = call.heartbeatDetails;
            if (result != null && !timedOut) {
                attemptsLog.add(String.format("%s tentativa %d em %s: ok", t.name, attempt, Fmt.t(start)));
                t.run.history.append(Kind.ACTIVITY_COMPLETED, t.cmd, t.name, result, now);
                break;
            }
            String why = timedOut ? "timeout " + timeoutKind + (hb != null ? " (último heartbeat: " + hb + ")" : "") : errType + ": " + errMsg;
            boolean retryable = timedOut || !t.o.retry().nonRetryable().contains(errType);
            boolean last = !retryable || t.o.retry().exhausted(attempt);
            attemptsLog.add(String.format("%s tentativa %d em %s: %s%s", t.name, attempt, Fmt.t(start), why,
                    last ? (retryable ? " → tentativas esgotadas" : " → não repetível") : " → nova tentativa em " + Fmt.d(t.o.retry().delayAfter(attempt))));
            if (last) {
                if (timedOut) t.run.history.append(Kind.ACTIVITY_TIMED_OUT, t.cmd, timeoutKind, why, now);
                else t.run.history.append(Kind.ACTIVITY_FAILED, t.cmd, errType, errMsg, now);
                break;
            }
            now += t.o.retry().delayAfter(attempt);
        }
        wake(t.run);
    }

    /** Uma query não pode suspender nem falhar para fora: só reexecuta até onde o histórico vai. */
    private static final class QueryHistoryGuard {
        static void run(Runnable r) {
            try {
                r.run();
            } catch (WorkflowContext.Suspend | WorkflowContext.ActivityFailure | WorkflowContext.ContinueAsNew ignored) {
                // fim do histórico
            }
        }
    }
}
