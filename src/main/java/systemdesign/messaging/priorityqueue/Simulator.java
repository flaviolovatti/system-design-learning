package systemdesign.messaging.priorityqueue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Simulação em passos de 1 ms, com um ou mais workers e relógio simulado. Em cada ms: primeiro as chegadas
 * (um sorteio por fluxo, na ordem dos fluxos), depois cada worker livre pega a próxima mensagem da política.
 * O serviço não é interrompido (sem preempção). Mesma semente, mesma saída; a página repete o mesmo laço.
 */
public final class Simulator {

    /** Métricas de um fluxo. Espera = do momento em que chegou até um worker pegar. */
    public static final class Stats {
        public final String name;
        public int arrived, served, rejected, evicted;
        public long workMs;
        long[] waits = new long[1024];
        int nw;
        public int pending;
        public long oldestPendingMs;

        Stats(String name) {
            this.name = name;
        }

        void addWait(long w) {
            if (nw == waits.length) {
                waits = Arrays.copyOf(waits, nw * 2);
            }
            waits[nw++] = w;
        }

        long[] sorted() {
            long[] s = Arrays.copyOf(waits, nw);
            Arrays.sort(s);
            return s;
        }

        /** Percentil por posição (nearest rank). */
        public long pct(double p) {
            if (nw == 0) {
                return 0;
            }
            long[] s = sorted();
            int idx = (int) Math.ceil(p / 100.0 * nw) - 1;
            return s[Math.max(0, idx)];
        }

        public long mean() {
            if (nw == 0) {
                return 0;
            }
            long t = 0;
            for (int i = 0; i < nw; i++) {
                t += waits[i];
            }
            return t / nw;
        }

        public long max() {
            long m = 0;
            for (int i = 0; i < nw; i++) {
                m = Math.max(m, waits[i]);
            }
            return m;
        }

        /** Pior espera vista: a maior entre as servidas e a da mais antiga que ficou na fila. */
        public long worst() {
            return Math.max(max(), oldestPendingMs);
        }
    }

    public static final class Result {
        public final Stats[] flows;
        public final long horizonMs;
        public final int maxQueue;
        public final long[] queueSamples;    // tamanho da fila a cada 1 s

        Result(Stats[] flows, long horizonMs, int maxQueue, long[] samples) {
            this.flows = flows;
            this.horizonMs = horizonMs;
            this.maxQueue = maxQueue;
            this.queueSamples = samples;
        }

        public Stats get(String name) {
            for (Stats s : flows) {
                if (s.name.equals(name)) {
                    return s;
                }
            }
            throw new IllegalArgumentException(name);
        }

        /** Fração do tempo de worker usada pelo fluxo. */
        public double share(String name, int workers) {
            return get(name).workMs / (double) (horizonMs * workers);
        }
    }

    public static Result run(Flow[] flows, Scheduler s, long horizonMs, int seed, int workers) {
        Rng rng = new Rng(seed);
        Stats[] st = new Stats[flows.length];
        for (int i = 0; i < flows.length; i++) {
            st[i] = new Stats(flows[i].name());
        }
        long[] busyUntil = new long[workers];
        List<Job> evicted = new ArrayList<>();
        List<Job> inQueue = new ArrayList<>();
        long seq = 0;
        int maxQ = 0;
        long[] samples = new long[(int) (horizonMs / 1000)];
        for (long t = 0; t < horizonMs; t++) {
            for (int f = 0; f < flows.length; f++) {
                if (rng.chance(flows[f].perHundredK())) {
                    Flow fl = flows[f];
                    Job j = new Job(seq++, f, fl.cls(), fl.tenant(), t, fl.serviceMs());
                    st[f].arrived++;
                    evicted.clear();
                    if (!s.offer(j, t, evicted)) {
                        st[f].rejected++;
                    }
                    for (Job e : evicted) {
                        st[e.flow()].evicted++;
                    }
                }
            }
            for (int w = 0; w < workers; w++) {
                if (busyUntil[w] <= t) {
                    Job j = s.poll(t);
                    if (j == null) {
                        break;
                    }
                    st[j.flow()].served++;
                    st[j.flow()].addWait(t - j.arrival());
                    st[j.flow()].workMs += Math.min(j.cost(), horizonMs - t);
                    busyUntil[w] = t + j.cost();
                }
            }
            maxQ = Math.max(maxQ, s.size());
            if ((t + 1) % 1000 == 0) {
                samples[(int) (t / 1000)] = s.size();
            }
        }
        // o que sobrou na fila: quantas e há quanto tempo a mais antiga espera
        Job j;
        while ((j = s.poll(horizonMs)) != null) {
            inQueue.add(j);
        }
        for (Job p : inQueue) {
            Stats x = st[p.flow()];
            x.pending++;
            x.oldestPendingMs = Math.max(x.oldestPendingMs, horizonMs - p.arrival());
        }
        return new Result(st, horizonMs, maxQ, samples);
    }
}
