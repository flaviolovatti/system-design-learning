package systemdesign.partitioning.consistency;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.function.IntConsumer;

/**
 * Seis implementações de um registrador replicado, rodando numa rede simulada (eventos discretos).
 * Cada uma é um jeito real de montar um banco; o verificador diz que garantia cada uma dá.
 */
final class Systems {

    private Systems() {
    }

    /** Relógio e rede simulados. Mensagem: 1 ms + exponencial de média 2 ms; 5% levam mais ~40 ms (cauda). */
    static final class Sim {
        private record Ev(double t, long seq, Runnable r) {
        }

        private final PriorityQueue<Ev> q = new PriorityQueue<>((a, b) -> a.t != b.t ? Double.compare(a.t, b.t) : Long.compare(a.seq, b.seq));
        final Random rnd;
        double now;
        double lagMean = 20;          // atraso extra da replicação assíncrona
        private long seq;

        Sim(long seed) {
            rnd = new Random(seed);
        }

        void after(double d, Runnable r) {
            q.add(new Ev(now + d, seq++, r));
        }

        double lat() {
            double l = 1 + exp(2);
            if (rnd.nextDouble() < 0.05) l += exp(40);
            return l;
        }

        double lag() {
            return lat() + exp(lagMean);
        }

        double exp(double mean) {
            return mean <= 0 ? 0 : -mean * Math.log(1 - rnd.nextDouble());
        }

        void run() {
            while (!q.isEmpty()) {
                Ev e = q.poll();
                now = e.t;
                e.r.run();
            }
        }
    }

    interface KvSystem {
        /** Chamado pelo cliente; {@code done} recebe o resultado (o valor lido, ou o gravado). */
        void invoke(int client, boolean write, int value, IntConsumer done);
    }

    /** Uma réplica: valor e versão (instante, cliente) para desempate. */
    static final class Replica {
        int value;
        double ts = -1;
        int tsClient = -1;

        boolean newer(double t, int c) {
            return t > ts || (t == ts && c > tsClient);
        }

        void apply(int v, double t, int c) {
            if (newer(t, c)) {
                value = v;
                ts = t;
                tsClient = c;
            }
        }
    }

    // ------------------------------------------------------------------------------------------

    /** 1. Líder único: toda leitura e escrita é executada no líder, uma de cada vez. */
    static KvSystem leader(Sim sim) {
        int[] reg = {0};
        return (client, write, value, done) -> sim.after(sim.lat(), () -> {
            int res = write ? (reg[0] = value) : reg[0];
            sim.after(sim.lat(), () -> done.accept(res));
        });
    }

    /** 2. Líder + 2 réplicas assíncronas; leituras numa réplica qualquer (como ler de uma read replica). */
    static KvSystem asyncReplicas(Sim sim) {
        Replica[] r = {new Replica(), new Replica(), new Replica()};
        return (client, write, value, done) -> {
            if (write) {
                sim.after(sim.lat(), () -> {
                    double ts = sim.now;
                    r[0].apply(value, ts, client);
                    for (int i = 1; i < 3; i++) {
                        Replica f = r[i];
                        sim.after(sim.lag(), () -> f.apply(value, ts, client));
                    }
                    sim.after(sim.lat(), () -> done.accept(value));
                });
            } else {
                Replica target = r[sim.rnd.nextInt(3)];
                sim.after(sim.lat(), () -> {
                    int v = target.value;
                    sim.after(sim.lat(), () -> done.accept(v));
                });
            }
        };
    }

    /** 3. Quórum N=3, W=2, R=2, sem read repair: a leitura devolve a maior versão entre as 2 primeiras respostas. */
    static KvSystem quorum(Sim sim, boolean writeBack) {
        Replica[] r = {new Replica(), new Replica(), new Replica()};
        return (client, write, value, done) -> {
            if (write) {
                double ts = sim.now;
                int[] acks = {0};
                for (Replica rep : r) {
                    sim.after(sim.lat(), () -> {
                        rep.apply(value, ts, client);
                        sim.after(sim.lat(), () -> {
                            if (++acks[0] == 2) done.accept(value);
                        });
                    });
                }
            } else {
                List<double[]> replies = new ArrayList<>();      // {valor, ts, cliente}
                boolean[] answered = {false};
                for (Replica rep : r) {
                    sim.after(sim.lat(), () -> {
                        double[] snap = {rep.value, rep.ts, rep.tsClient};
                        sim.after(sim.lat(), () -> {
                            replies.add(snap);
                            if (replies.size() != 2 || answered[0]) return;
                            answered[0] = true;
                            double[] best = replies.get(0)[1] > replies.get(1)[1]
                                    || (replies.get(0)[1] == replies.get(1)[1] && replies.get(0)[2] >= replies.get(1)[2]) ? replies.get(0) : replies.get(1);
                            int v = (int) best[0];
                            if (!writeBack) {
                                done.accept(v);
                                return;
                            }
                            // ABD: antes de responder, garante que uma maioria tem esse valor (write-back)
                            int[] acks = {0};
                            for (Replica rep2 : r) {
                                sim.after(sim.lat(), () -> {
                                    rep2.apply(v, best[1], (int) best[2]);
                                    sim.after(sim.lat(), () -> {
                                        if (++acks[0] == 2) done.accept(v);
                                    });
                                });
                            }
                        });
                    });
                }
            }
        };
    }

    /** 4. Multi-líder com last-write-wins pelo relógio de cada cliente (desalinhado até ±40 ms); lê de uma réplica qualquer. */
    static KvSystem lwwSkewed(Sim sim, int clients) {
        Replica[] r = {new Replica(), new Replica(), new Replica()};
        double[] skew = new double[clients];
        for (int c = 0; c < clients; c++) skew[c] = (sim.rnd.nextDouble() * 2 - 1) * 40;
        return (client, write, value, done) -> {
            int home = sim.rnd.nextInt(3);
            if (write) {
                double ts = sim.now + skew[client];
                sim.after(sim.lat(), () -> {
                    r[home].apply(value, ts, client);
                    for (int i = 0; i < 3; i++) {
                        if (i == home) continue;
                        Replica other = r[i];
                        sim.after(sim.lag(), () -> other.apply(value, ts, client));
                    }
                    sim.after(sim.lat(), () -> done.accept(value));
                });
            } else {
                sim.after(sim.lat(), () -> {
                    int v = r[home].value;
                    sim.after(sim.lat(), () -> done.accept(v));
                });
            }
        };
    }

    /** 5. Eventual com sessão fixa: cada cliente fala sempre com a "sua" réplica; replicação assíncrona com LWW e relógio certo. */
    static KvSystem stickyEventual(Sim sim) {
        Replica[] r = {new Replica(), new Replica(), new Replica()};
        return (client, write, value, done) -> {
            int home = client % 3;
            if (write) {
                sim.after(sim.lat(), () -> {
                    double ts = sim.now;
                    r[home].apply(value, ts, client);
                    for (int i = 0; i < 3; i++) {
                        if (i == home) continue;
                        Replica other = r[i];
                        sim.after(sim.lag(), () -> other.apply(value, ts, client));
                    }
                    sim.after(sim.lat(), () -> done.accept(value));
                });
            } else {
                sim.after(sim.lat(), () -> {
                    int v = r[home].value;
                    sim.after(sim.lat(), () -> done.accept(v));
                });
            }
        };
    }

    // ------------------------------------------------------------------------------------------

    enum Kind {
        LEADER("líder único"),
        ASYNC("réplica assíncrona qualquer"),
        QUORUM("quórum 2 de 3, sem read repair"),
        QUORUM_ABD("quórum 2 de 3 + write-back (ABD)"),
        LWW_SKEW("multi-líder, LWW, relógios ±40 ms"),
        STICKY("eventual, réplica fixa por cliente");

        final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    static KvSystem build(Kind k, Sim sim, int clients) {
        return switch (k) {
            case LEADER -> leader(sim);
            case ASYNC -> asyncReplicas(sim);
            case QUORUM -> quorum(sim, false);
            case QUORUM_ABD -> quorum(sim, true);
            case LWW_SKEW -> lwwSkewed(sim, clients);
            case STICKY -> stickyEventual(sim);
        };
    }

    /**
     * Roda {@code clients} clientes, cada um com {@code opsPerClient} operações em sequência (metade escritas),
     * com 0 a 5 ms de pausa entre elas, e devolve o histórico registrado.
     */
    static List<Op> history(Kind kind, int clients, int opsPerClient, long seed, double lagMean) {
        Sim sim = new Sim(seed);
        sim.lagMean = lagMean;
        KvSystem sys = build(kind, sim, clients);
        List<Op> ops = new ArrayList<>();
        int[] id = {0};
        for (int c = 0; c < clients; c++) {
            int client = c;
            int[] left = {opsPerClient};
            int[] seqNo = {0};
            Runnable[] next = new Runnable[1];
            next[0] = () -> {
                if (left[0]-- <= 0) return;
                boolean write = sim.rnd.nextBoolean();
                int value = write ? (client + 1) * 1000 + (++seqNo[0]) : 0;
                double start = sim.now;
                sys.invoke(client, write, value, res -> {
                    ops.add(new Op(id[0]++, client, write, res, start, sim.now));
                    sim.after(sim.rnd.nextDouble() * 5, next[0]);
                });
            };
            sim.after(sim.rnd.nextDouble() * 5, next[0]);
        }
        sim.run();
        return Op.normalize(ops);
    }
}
