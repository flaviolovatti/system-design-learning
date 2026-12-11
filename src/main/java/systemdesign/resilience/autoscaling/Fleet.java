package systemdesign.resilience.autoscaling;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Frota simulada minuto a minuto.
 *
 * Premissas (declaradas na página):
 *  - Cada instância pronta atende 100 req/s a 100% de CPU.
 *  - Instância nova: {@code bootMin} minutos subindo (custa, não atende), depois {@code warmMin} minutos
 *    aquecendo a 50% (cache frio, JIT), depois pronta.
 *  - O autoscaler decide uma vez por minuto olhando a métrica do minuto anterior.
 *  - SLO: um minuto está fora do SLO se a utilização passa de 85% (a latência dispara perto de 100%)
 *    ou se sobra demanda além da capacidade.
 *  - Excesso além da capacidade: com {@code shed}, é recusado na hora (erro rápido); sem, vai para uma
 *    fila e a latência cresce (backlog ÷ capacidade).
 */
final class Fleet {

    interface Policy {
        int desired(Fleet f, int minute);
        String name();
    }

    // configuração
    int bootMin = 3, warmMin = 2, min = 2, max = 60;
    boolean shed = true, drain = true;
    double retryFactor = 0;          // fração das requisições falhas que voltam como retentativa no minuto seguinte

    // estado
    private final Deque<Integer> starting = new ArrayDeque<>();   // minuto em que cada instância foi pedida
    int ready;
    final double[] demand;
    double lastCpu, lastArrival, backlog, pendingRetries;
    int actions, scaleIns, minutesOutOfSlo, peakInstances;
    double instanceMinutes, dropped, lostOnScaleIn, latePerMinute, maxLatencyS;
    final int[] fleetSize, readySize;
    final double[] cpuSeries, servedSeries;

    Fleet(double[] demand, int initial) {
        this.demand = demand;
        this.ready = initial;
        fleetSize = new int[demand.length];
        readySize = new int[demand.length];
        cpuSeries = new double[demand.length];
        servedSeries = new double[demand.length];
    }

    int total() {
        return ready + starting.size();
    }

    /** Capacidade em req/s agora: prontas a 100%, aquecendo a 50%. */
    private double capacity(int m) {
        double c = ready * 100.0;
        for (int asked : starting) {
            int age = m - asked;
            if (age >= bootMin) c += 50;
        }
        return c;
    }

    void run(Policy p, int from, int to) {
        for (int m = from; m < to; m++) {
            // instâncias que terminaram de aquecer viram prontas
            while (!starting.isEmpty() && m - starting.peekFirst() >= bootMin + warmMin) {
                starting.pollFirst();
                ready++;
            }
            double retries = pendingRetries;
            double arrival = demand[m] + retries;
            pendingRetries = 0;
            double cap = capacity(m);
            double want = arrival + backlog;
            double served = Math.min(want, cap);
            double excess = want - served;
            if (shed) {
                dropped += excess * 60;
                pendingRetries = excess * (demand[m] / arrival) * retryFactor;   // só as originais que falharam voltam
                backlog = 0;
            } else {
                backlog = excess;
                double latency = cap > 0 ? backlog / cap : 999;
                maxLatencyS = Math.max(maxLatencyS, latency);
                if (latency > 2) latePerMinute += served * 60;   // cliente já desistiu (timeout de 2 s)
            }
            double cpu = cap > 0 ? Math.min(1, want / cap) : 1;
            if (cpu > 0.85 || excess > 0) minutesOutOfSlo++;
            lastCpu = cpu;
            lastArrival = arrival;
            instanceMinutes += total();
            fleetSize[m] = total();
            readySize[m] = ready;
            cpuSeries[m] = cpu;
            servedSeries[m] = served;
            peakInstances = Math.max(peakInstances, total());

            // decisão para o próximo minuto
            int target = Math.max(min, Math.min(max, p.desired(this, m)));
            int now = total();
            if (target > now) {
                for (int i = 0; i < target - now; i++) starting.addLast(m);
                actions++;
            } else if (target < now) {
                int remove = Math.min(now - target, ready - 1);
                if (remove > 0) {
                    if (!drain) lostOnScaleIn += remove * Math.min(100, served / Math.max(1, ready)) * 2;  // ~2 s de requisições em voo por instância
                    ready -= remove;
                    actions++;
                    scaleIns++;
                }
            }
        }
    }

    double instanceHours() {
        return instanceMinutes / 60;
    }
}
