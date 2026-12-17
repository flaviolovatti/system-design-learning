package systemdesign.traffic.authorization;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Modelos de operação: o problema do "new enemy" e os zookies (cenário 6), e onde avaliar a autorização,
 * com latência e queda do serviço (cenário 8). Tempo simulado, semente fixa, premissas declaradas nos campos.
 */
final class Ops {

    // ------------------------------------------------------------------ cenário 6

    /** Premissas: leitura numa réplica 1 ms; no líder (outra região) 8 ms; atraso de replicação exponencial de média 400 ms. */
    static final double REPLICA_MS = 1, LEADER_MS = 8, LAG_MEAN_MS = 400;

    record EnemyRow(String policy, int violations, double meanMs, double forwardedPct) {
    }

    /**
     * Em cada tentativa: em t = 0 o acesso do Bruno à pasta é removido; em c ∈ [0, 1 s) entra um conteúdo novo
     * no documento; em r = c + [0, 2 s) o Bruno abre o documento. Antes de t = 0 ele tinha aberto o documento
     * (há até 30 s), com resposta "sim". Violação = o Bruno vê o conteúdo novo.
     */
    static List<EnemyRow> newEnemy(int trials, int seed) {
        Rng r = new Rng(seed);
        double[] c = new double[trials], rd = new double[trials], lag = new double[trials], last = new double[trials];
        for (int i = 0; i < trials; i++) {
            c[i] = r.next() * 1000;
            rd[i] = c[i] + r.next() * 2000;
            lag[i] = r.exp(LAG_MEAN_MS);
            last[i] = -r.next() * 30_000;
        }
        List<EnemyRow> rows = new ArrayList<>();
        String[] names = {"réplica mais próxima (snapshot = agora − atraso)", "snapshot fixo 10 s no passado (para acertar o cache)",
                "cache de decisão por 30 s + réplica", "zookie do conteúdo (no mínimo tão novo quanto)", "sempre consistente (líder)"};
        for (int p = 0; p < names.length; p++) {
            int viol = 0, fwd = 0;
            double ms = 0;
            for (int i = 0; i < trials; i++) {
                double snap = rd[i] - lag[i];
                boolean v;
                double t = REPLICA_MS;
                switch (p) {
                    case 0 -> v = snap < 0;
                    case 1 -> v = rd[i] - 10_000 < 0;
                    case 2 -> v = rd[i] - last[i] < 30_000 || snap < 0;
                    case 3 -> {
                        v = false;
                        if (snap < c[i]) { fwd++; t = LEADER_MS; } // a réplica ainda não chegou no zookie: vai ao líder
                    }
                    default -> { v = false; t = LEADER_MS; fwd++; }
                }
                if (v) viol++;
                ms += t;
            }
            rows.add(new EnemyRow(names[p], viol, ms / trials, 100.0 * fwd / trials));
        }
        return rows;
    }

    // ------------------------------------------------------------------ cenário 8

    /** Premissas: RTT até o serviço de authz log-normal, mediana 1,0 ms, σ = 0,4, 1% das chamadas × 10; 0,3 ms de avaliação no servidor. */
    record Placement(String how, double p50, double p99) {
    }

    static List<Placement> placement(int pages, int items, int seed) {
        Rng r = new Rng(seed);
        double[][] v = new double[4][pages];
        for (int i = 0; i < pages; i++) {
            double seq = 0, par = 0;
            for (int k = 0; k < items; k++) {
                double rtt = 1.0 * Math.exp(0.4 * r.gauss());
                if (r.chance(0.01)) rtt *= 10;
                seq += rtt + 0.3;
                par = Math.max(par, rtt + 0.3);
            }
            double rtt = 1.0 * Math.exp(0.4 * r.gauss());
            if (r.chance(0.01)) rtt *= 10;
            v[0][i] = seq;
            v[1][i] = par;
            v[2][i] = rtt + 0.3 + (items - 1) * 0.05;
            v[3][i] = items * 0.02;
        }
        String[] names = {items + " chamadas em sequência", items + " chamadas em paralelo", "uma BatchCheck com " + items + " itens",
                "avaliador local (biblioteca ou sidecar com réplica)"};
        List<Placement> out = new ArrayList<>();
        for (int k = 0; k < 4; k++) {
            double[] s = v[k].clone();
            Arrays.sort(s);
            out.add(new Placement(names[k], s[(int) Math.ceil(0.5 * pages) - 1], s[(int) Math.ceil(0.99 * pages) - 1]));
        }
        return out;
    }

    record Outage(String how, long errors, long wronglyDenied, long wronglyAllowed) {
    }

    /**
     * Queda de 60 s do serviço de authz a 2.000 req/s. Chaves (pessoa, documento) com popularidade Zipf entre 50.000;
     * 5% das chaves são "não". Cache local de decisões com TTL de 30 s, aquecido no minuto anterior.
     */
    static List<Outage> outage(int seed) {
        final int KEYS = 50_000, RATE = 2000, WARM_S = 60, OUT_S = 60;
        final double TTL_MS = 30_000;
        Rng r = new Rng(seed);
        boolean[] deny = new boolean[KEYS];
        for (int k = 0; k < KEYS; k++) deny[k] = r.chance(0.05);
        double[] cum = new double[KEYS];
        double acc = 0;
        for (int k = 0; k < KEYS; k++) cum[k] = acc += 1.0 / (k + 1);
        double[] lastSeen = new double[KEYS];
        Arrays.fill(lastSeen, Double.NEGATIVE_INFINITY);
        long total = 0, denies = 0, misses = 0, missDenies = 0;
        int n = (WARM_S + OUT_S) * RATE;
        for (int i = 0; i < n; i++) {
            double t = i * 1000.0 / RATE;
            int k = Arrays.binarySearch(cum, r.next() * acc);
            if (k < 0) k = -k - 1;
            if (t < WARM_S * 1000) {
                lastSeen[k] = t;
                continue;
            }
            total++;
            if (deny[k]) denies++;
            if (t - lastSeen[k] >= TTL_MS) {
                misses++;
                if (deny[k]) missDenies++;
            }
            // durante a queda o cache não é renovado: a entrada envelhece a partir da última decisão de antes da queda
        }
        List<Outage> out = new ArrayList<>();
        out.add(new Outage("fail closed, sem cache", total, total - denies, 0));
        out.add(new Outage("fail open, sem cache", 0, 0, denies));
        out.add(new Outage("fail closed + cache de 30 s", misses, misses - missDenies, 0));
        out.add(new Outage("fail open + cache de 30 s", 0, 0, missDenies));
        return out;
    }
}
