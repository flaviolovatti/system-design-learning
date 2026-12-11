package systemdesign.partitioning.paxos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Multi-Paxos: uma sequência de decisões (um log de comandos), uma instância de Paxos por posição (slot).
 *
 * Paxos "puro" por slot custa duas idas e voltas por comando (prepare + accept). A otimização que todo
 * sistema real usa: um LÍDER estável faz a fase 1 UMA vez, para todos os slots dali em diante
 * ({@code prepare(n, a partir do slot s)}). Enquanto ninguém com número maior aparecer, cada comando
 * custa só a fase 2: uma ida e volta. Com vários comandos em voo ao mesmo tempo (pipeline), a vazão
 * passa a depender da banda, não da latência.
 *
 * Diferença para o Raft (exemplo 11): em Paxos, cada slot é decidido de forma independente, então o log
 * pode ter BURACOS (o slot 4 decidido e o 3 não). Um novo líder descobre, na fase 1, o que pode ter sido
 * escolhido em cada slot e preenche os buracos com no-op. No Raft, a regra de eleição garante que o líder
 * já tem todas as entradas commitadas, e o log não tem buracos.
 */
final class MultiPaxos {

    record Accepted(long ballot, String value) {
    }

    /** Acceptor de Multi-Paxos: uma promessa só (vale para todos os slots) e um aceito por slot. */
    static final class MultiAcceptor {
        final String name;
        long promised = -1;
        final TreeMap<Integer, Accepted> accepted = new TreeMap<>();

        MultiAcceptor(String name) {
            this.name = name;
        }

        /** prepare para todos os slots a partir de {@code fromSlot}: devolve o que já aceitou neles. */
        Map<Integer, Accepted> prepare(long ballot, int fromSlot) {
            if (ballot <= promised) return null;
            promised = ballot;
            return new TreeMap<>(accepted.tailMap(fromSlot, true));
        }

        boolean accept(int slot, long ballot, String value) {
            if (ballot < promised) return false;
            promised = ballot;
            accepted.put(slot, new Accepted(ballot, value));
            return true;
        }

        /** Paxos "puro": um acceptor de decisão única por slot, cada um com a sua promessa. */
        private final Map<Integer, Acceptor> perSlot = new HashMap<>();

        boolean prepareSlot(int slot, long ballot) {
            return perSlot.computeIfAbsent(slot, k -> new Acceptor(name)).prepare(ballot).ok();
        }

        boolean acceptSlot(int slot, long ballot, String value) {
            return perSlot.computeIfAbsent(slot, k -> new Acceptor(name)).accept(ballot, value);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Vazão: Paxos por slot × líder estável × líder estável com pipeline, na rede simulada.
    // ---------------------------------------------------------------------------------------

    record Throughput(int commands, double elapsedMs, long messages, double meanLatencyMs) {
    }

    enum Mode { PAXOS_PER_SLOT, STABLE_LEADER }

    static Throughput run(Mode mode, int commands, int window, long seed) {
        Net net = new Net(seed);
        List<MultiAcceptor> acc = new ArrayList<>();
        for (int i = 1; i <= 5; i++) acc.add(new MultiAcceptor("A" + i));
        int majority = acc.size() / 2 + 1;
        long ballot = 11;
        double[] start = new double[commands];
        double[] end = new double[commands];
        int[] next = {0}, finished = {0};
        boolean[] prepared = {false};

        Runnable[] issue = new Runnable[1];
        issue[0] = () -> {
            while (next[0] < commands && next[0] - finished[0] < window) {
                int slot = next[0]++;
                start[slot] = net.now;
                Runnable phase2 = () -> {
                    int[] acks = {0};
                    for (MultiAcceptor a : acc) {
                        net.send("líder", a.name, "accept", () -> {
                            boolean ok = mode == Mode.PAXOS_PER_SLOT ? a.acceptSlot(slot, ballot, "cmd-" + slot) : a.accept(slot, ballot, "cmd-" + slot);
                            if (ok) {
                                net.send(a.name, "líder", "aceito", () -> {
                                    if (++acks[0] == majority) {
                                        end[slot] = net.now;
                                        finished[0]++;
                                        issue[0].run();
                                    }
                                });
                            }
                        });
                    }
                };
                if (mode == Mode.PAXOS_PER_SLOT || !prepared[0]) {
                    prepared[0] = mode == Mode.STABLE_LEADER;
                    int[] promises = {0};
                    for (MultiAcceptor a : acc) {
                        net.send("líder", a.name, "prepare", () -> {
                            // Paxos por slot: cada slot é uma instância independente (promessa só daquele slot).
                            // Líder estável: uma promessa vale para este slot e todos os seguintes.
                            boolean ok = mode == Mode.PAXOS_PER_SLOT ? a.prepareSlot(slot, ballot) : a.prepare(ballot, slot) != null;
                            if (ok) {
                                net.send(a.name, "líder", "promessa", () -> {
                                    if (++promises[0] == majority) phase2.run();
                                });
                            }
                        });
                    }
                } else {
                    phase2.run();
                }
            }
        };
        issue[0].run();
        net.runUntil(1e9);
        double sum = 0;
        for (int i = 0; i < commands; i++) sum += end[i] - start[i];
        return new Throughput(commands, maxOf(end), net.messages, sum / commands);
    }

    private static double maxOf(double[] a) {
        double m = 0;
        for (double v : a) m = Math.max(m, v);
        return m;
    }

    // ---------------------------------------------------------------------------------------
    // Troca de líder com buracos no log (sem rede: passo a passo, para a demo imprimir).
    // ---------------------------------------------------------------------------------------

    /** O novo líder roda a fase 1 com {@code quorum} e decide o que propor em cada slot a partir de {@code fromSlot}. */
    static Map<Integer, String> recover(List<MultiAcceptor> quorum, long ballot, int fromSlot, int lastSlot, List<String> notes) {
        Map<Integer, Accepted> best = new HashMap<>();
        for (MultiAcceptor a : quorum) {
            Map<Integer, Accepted> got = a.prepare(ballot, fromSlot);
            if (got == null) throw new IllegalStateException(a.name + " recusou");
            for (Map.Entry<Integer, Accepted> e : got.entrySet()) {
                Accepted cur = best.get(e.getKey());
                if (cur == null || e.getValue().ballot() > cur.ballot()) best.put(e.getKey(), e.getValue());
            }
        }
        Map<Integer, String> plan = new TreeMap<>();
        for (int s = fromSlot; s <= lastSlot; s++) {
            Accepted a = best.get(s);
            if (a != null) {
                plan.put(s, a.value());
                notes.add("slot " + s + ": alguém do quórum aceitou " + a.value() + " (proposta " + Acceptor.ballot(a.ballot()) + ") → repropõe " + a.value());
            } else {
                plan.put(s, "no-op");
                notes.add("slot " + s + ": ninguém do quórum aceitou nada → preenche com no-op");
            }
        }
        for (MultiAcceptor a : quorum) for (Map.Entry<Integer, String> e : plan.entrySet()) a.accept(e.getKey(), ballot, e.getValue());
        return plan;
    }
}
