package systemdesign.messaging.durableexecution;

/**
 * Uma atividade: o código com efeito colateral (cobrar, reservar, mandar e-mail). Roda fora do workflow,
 * num worker, com retry e timeouts. A execução é at-least-once: pode rodar mais de uma vez.
 */
@FunctionalInterface
public interface Activity {

    String execute(Call call);

    /** O que a atividade vê de uma tentativa: número da tentativa, chave estável e heartbeat. */
    final class Call {
        final String input;
        final int attempt;
        final String idempotencyKey;
        final String lastHeartbeat;
        long elapsedMs;
        long lastHeartbeatAtMs;
        long maxHeartbeatGapMs;
        String heartbeatDetails;

        Call(String input, int attempt, String idempotencyKey, String lastHeartbeat) {
            this.input = input;
            this.attempt = attempt;
            this.idempotencyKey = idempotencyKey;
            this.lastHeartbeat = lastHeartbeat;
            this.heartbeatDetails = lastHeartbeat;
        }

        public String input() { return input; }

        public int attempt() { return attempt; }

        /** workflowId + índice do comando: igual em todas as tentativas da mesma chamada. */
        public String idempotencyKey() { return idempotencyKey; }

        /** Detalhes do último heartbeat de uma tentativa anterior (null se não houve). */
        public String lastHeartbeat() { return lastHeartbeat; }

        /** Simula trabalho: avança o relógio da tentativa. */
        public void work(long ms) {
            elapsedMs += ms;
        }

        public void heartbeat(String details) {
            maxHeartbeatGapMs = Math.max(maxHeartbeatGapMs, elapsedMs - lastHeartbeatAtMs);
            lastHeartbeatAtMs = elapsedMs;
            heartbeatDetails = details;
        }
    }

    /** Erro de negócio ou de infraestrutura lançado pela atividade. */
    final class Error extends RuntimeException {
        final String type;

        public Error(String type, String message) {
            super(message);
            this.type = type;
        }
    }

    /** O processo do worker morreu durante a tentativa: ninguém avisa o servidor; só o timeout percebe. */
    final class WorkerCrash extends RuntimeException {
        public WorkerCrash() {
            super("worker morreu", null, false, false);
        }
    }
}
