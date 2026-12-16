package systemdesign.messaging.durableexecution;

/**
 * Opções de uma chamada de atividade: fila de tarefas, timeouts (0 = sem timeout) e política de retry.
 *
 * @param scheduleToStartMs quanto a tarefa pode esperar na fila até um worker pegá-la (não se repete)
 * @param startToCloseMs    quanto uma tentativa pode durar depois de começar
 * @param heartbeatMs       quanto o worker pode ficar sem mandar heartbeat durante uma tentativa
 */
public record ActivityOptions(String queue, long scheduleToStartMs, long startToCloseMs, long heartbeatMs, RetryPolicy retry) {

    public static ActivityOptions of(long startToCloseMs) {
        return new ActivityOptions("padrao", 0, startToCloseMs, 0, RetryPolicy.defaults());
    }

    public ActivityOptions queue(String q, long scheduleToStartMs) {
        return new ActivityOptions(q, scheduleToStartMs, startToCloseMs, heartbeatMs, retry);
    }

    public ActivityOptions heartbeat(long ms) {
        return new ActivityOptions(queue, scheduleToStartMs, startToCloseMs, ms, retry);
    }

    public ActivityOptions retry(RetryPolicy r) {
        return new ActivityOptions(queue, scheduleToStartMs, startToCloseMs, heartbeatMs, r);
    }
}
