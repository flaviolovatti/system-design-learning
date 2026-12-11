package systemdesign.observability.logs;

/**
 * O agente de logs de uma máquina, segundo a segundo: a aplicação escreve, o agente guarda num buffer
 * e envia ao transporte (um log particionado, como o do exemplo 22) até uma capacidade fixa por segundo.
 *
 * Quando a aplicação produz mais do que o agente consegue enviar (o pico de um incidente), o buffer enche.
 * O que acontece daí é a política:
 *  - MEMORY: buffer pequeno em memória; o que não cabe é descartado (sem escolher o quê).
 *  - DISK: buffer grande em disco; nada se perde, mas os logs chegam atrasados.
 *  - BACKPRESSURE: buffer pequeno e, cheio, a aplicação espera para escrever o log (o log nunca se perde,
 *    mas as requisições do usuário ficam travadas no logger).
 *  - SAMPLING: buffer pequeno, mas o que não cabe é descartado por prioridade: primeiro DEBUG, depois INFO,
 *    depois WARN; ERROR e auditoria só se nada mais sobrar para descartar.
 *
 * Contas por nível (frações por segundo), sem gerar objeto por linha.
 */
final class Pipeline {

    enum Policy { MEMORY, DISK, BACKPRESSURE, SAMPLING }

    static final class Result {
        long produced, shipped, lost, lostError, lostAudit, lostDebugInfo, lostWarn;
        long naiveAuditLost;        // auditoria que se perderia se fosse tratada como INFO comum na amostragem
        long blockedLines;          // pico de linhas presas na aplicação esperando o logger (backpressure)
        int blockedSeconds;         // segundos com a aplicação travada no logger
        double maxAppWaitSec;       // quanto tempo a última linha presa espera para ser escrita
        double maxDelaySec;         // atraso máximo entre escrever e o log sair do agente
        int drainedAt = -1;         // segundo em que o buffer voltou a zero depois do pico
        int sampledSeconds;         // segundos em que a amostragem precisou descartar
    }

    /** Frações por nível: [DEBUG, INFO, WARN, ERROR]; auditoria é 0,5% (contada dentro de INFO). */
    static final double[] NORMAL = {0.60, 0.30, 0.07, 0.03};
    static final double[] INCIDENT = {0.40, 0.20, 0.20, 0.20};
    static final double AUDIT = 0.005;

    final int baseRate, incidentRate, capacity, start, end, horizon;
    final long bufferCap;

    Pipeline(int baseRate, int incidentRate, int capacity, int start, int end, int horizon, long bufferCap) {
        this.baseRate = baseRate; this.incidentRate = incidentRate; this.capacity = capacity;
        this.start = start; this.end = end; this.horizon = horizon; this.bufferCap = bufferCap;
    }

    Result run(Policy p) {
        Result r = new Result();
        double buf = 0, appBacklog = 0;
        for (int t = 0; t < horizon; t++) {
            boolean inc = t >= start && t < end;
            double[] f = inc ? INCIDENT : NORMAL;
            double arr = inc ? incidentRate : baseRate;
            r.produced += (long) arr;
            double accepted = arr;

            double room = (p == Policy.DISK ? Double.MAX_VALUE : bufferCap - buf) + capacity;
            if (p == Policy.BACKPRESSURE) {
                double want = accepted + appBacklog;     // o que a aplicação precisa escrever, incluindo o que já esperava
                accepted = Math.min(want, room);
                appBacklog = want - accepted;            // o resto fica preso nas threads da aplicação
                if (appBacklog > 0) r.blockedSeconds++;
                r.blockedLines = Math.max(r.blockedLines, (long) appBacklog);
                r.maxAppWaitSec = Math.max(r.maxAppWaitSec, appBacklog / capacity);
            } else if (accepted > room && p == Policy.SAMPLING) {
                double excess = accepted - room;
                r.lost += (long) excess; r.sampledSeconds++;
                double[] lv = {arr * f[0], arr * f[1] - arr * AUDIT, arr * f[2], arr * f[3] + arr * AUDIT};
                double[] cut = new double[4];
                for (int i = 0; i < 4 && excess > 0; i++) { cut[i] = Math.min(lv[i], excess); excess -= cut[i]; }
                r.lostDebugInfo += (long) (cut[0] + cut[1]); r.lostWarn += (long) cut[2];
                r.lostError += (long) (cut[3] * f[3] / (f[3] + AUDIT)); r.lostAudit += (long) (cut[3] * AUDIT / (f[3] + AUDIT));
                // se auditoria fosse INFO comum, perderia a mesma fração que o INFO perdeu
                r.naiveAuditLost += (long) (arr * AUDIT * (cut[1] / lv[1]));
                accepted = room;
            } else if (accepted > room) {
                double excess = accepted - room;
                {
                    r.lost += (long) excess;
                    double share = excess / accepted;   // o descarte não escolhe: atinge todos os níveis por igual
                    r.lostError += (long) (arr * f[3] * share);
                    r.lostAudit += (long) (arr * AUDIT * share);
                    r.lostDebugInfo += (long) (arr * (f[0] + f[1]) * share);
                    r.lostWarn += (long) (arr * f[2] * share);
                    accepted = room;
                }
            }
            buf += accepted;
            double sent = Math.min(capacity, buf);
            buf -= sent; r.shipped += (long) sent;
            r.maxDelaySec = Math.max(r.maxDelaySec, buf / capacity);
            if (t >= end && buf < 1 && appBacklog < 1 && r.drainedAt < 0) r.drainedAt = t;
        }
        return r;
    }
}
