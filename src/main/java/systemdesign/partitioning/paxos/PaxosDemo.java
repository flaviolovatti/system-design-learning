package systemdesign.partitioning.paxos;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo de Paxos em 7 cenários.
 * Acompanhe a saída junto com docs/partitioning/47-paxos.html.
 */
public class PaxosDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_happyPath();
        scenario2_theRule();
        scenario3_duel();
        scenario4_failures();
        scenario5_multiPaxos();
        scenario6_leaderChangeWithHoles();
        scenario7_chaos();
    }

    /** Um proposer, cinco acceptors, nenhuma falha: duas idas e voltas. */
    static void scenario1_happyPath() {
        title("Cenário 1 — Caminho feliz: 1 proposer, 5 acceptors (rede 5 ms + ~3 ms)");
        Net net = new Net(1);
        net.tracing = true;
        List<Acceptor> acc = acceptors(5);
        Learner learner = new Learner(5);
        Proposer p = new Proposer("P1", 1, "pedido-42", net, acc, learner);
        p.start();
        net.runUntil(1_000);
        net.trace.forEach(l -> System.out.println("  " + l));
        System.out.printf("  escolhido: %s em %.1f ms · %d mensagens · %d rodada(s)%n", learner.chosen, p.decidedAt, net.messages, p.rounds);
        System.out.println("  estado final: " + acc);
        System.out.println("  » Fase 1 (prepare/promessa) reserva o número 1.1; fase 2 (accept/aceito) grava o valor. Bastou uma maioria (3 de 5).");
    }

    /** Sem a regra "adote o valor aceito de maior número", dois valores diferentes seriam escolhidos. */
    static void scenario2_theRule() {
        title("Cenário 2 — A regra-chave: o proposer adota o valor aceito de maior número");
        for (boolean useRule : new boolean[]{true, false}) {
            List<Acceptor> acc = acceptors(5);
            Acceptor a1 = acc.get(0), a2 = acc.get(1), a3 = acc.get(2), a4 = acc.get(3), a5 = acc.get(4);
            Learner learner = new Learner(5);
            System.out.println(useRule ? "  COM a regra:" : "  SEM a regra (o proposer sempre propõe o próprio valor):");
            long b1 = 11, b2 = 22;
            for (Acceptor a : List.of(a1, a2, a3)) a.prepare(b1);
            for (Acceptor a : List.of(a1, a2, a3)) if (a.accept(b1, "A")) learner.onAccepted(a.name, b1, "A", 0);
            System.out.println("    P1 (1.1): prepare e accept em A1, A2, A3 → \"A\" ESCOLHIDO (maioria). Os accept para A4 e A5 se perdem.");
            List<Acceptor.Promise> promises = new ArrayList<>();
            for (Acceptor a : List.of(a3, a4, a5)) promises.add(a.prepare(b2));
            System.out.println("    P2 (2.2) quer \"B\": prepare em A3, A4, A5 → promessas: " + promises.stream()
                    .map(p -> p.acceptedValue() == null ? "nada aceito" : "aceitou " + Acceptor.ballot(p.acceptedBallot()) + "=" + p.acceptedValue()).toList());
            String v = "B";
            if (useRule) {
                long best = -1;
                for (Acceptor.Promise p : promises) if (p.acceptedValue() != null && p.acceptedBallot() > best) { best = p.acceptedBallot(); v = p.acceptedValue(); }
            }
            for (Acceptor a : List.of(a3, a4, a5)) if (a.accept(b2, v)) learner.onAccepted(a.name, b2, v, 1);
            System.out.printf("    P2 propõe \"%s\" e A3, A4, A5 aceitam → escolhidos: %s → %s%n", v, learner.chosen,
                    learner.safe() ? "SEGURO: continua um valor só" : "VIOLAÇÃO: dois valores escolhidos");
            System.out.println("    estado: " + acc);
        }
        System.out.println("  » Duas maiorias de 5 sempre têm pelo menos 1 acceptor em comum (aqui, o A3).");
        System.out.println("  » É por ele que o valor já escolhido chega ao proposer seguinte. Ignorar o que ele conta quebra o protocolo.");
    }

    /** Dois proposers ao mesmo tempo: cada prepare novo invalida o accept do outro. */
    static void scenario3_duel() {
        title("Cenário 3 — Duelo de proposers");
        System.out.println("  pior caso (escalonamento adversarial, passo a passo):");
        List<Acceptor> acc = acceptors(5);
        List<Acceptor> q = acc.subList(0, 3);
        long r1 = 1, r2 = 1;
        boolean chosen = false;
        int rounds;
        for (rounds = 1; rounds <= 50 && !chosen; rounds++) {
            long b1 = r1 * 10 + 1;
            for (Acceptor a : q) a.prepare(b1);                          // P1 ganha as promessas
            long b2 = Math.max(r2, r1) * 10 + 2;
            for (Acceptor a : q) a.prepare(b2);                          // P2 promete por cima, antes do accept de P1
            int ok1 = 0;
            for (Acceptor a : q) if (a.accept(b1, "X")) ok1++;          // accept de P1 é recusado
            r1 = b2 / 10 + 1;
            long b1n = r1 * 10 + 1;
            for (Acceptor a : q) a.prepare(b1n);                         // P1 tenta de novo, por cima de P2
            int ok2 = 0;
            for (Acceptor a : q) if (a.accept(b2, "Y")) ok2++;          // accept de P2 é recusado
            r2 = r1 + 1;
            chosen = ok1 >= 3 || ok2 >= 3;
            if (rounds <= 2) System.out.printf("    rodada %d: P1 prepara %s, P2 prepara %s, accept de P1 recusado (%d/3), P1 prepara %s, accept de P2 recusado (%d/3)%n",
                    rounds, Acceptor.ballot(b1), Acceptor.ballot(b2), ok1, Acceptor.ballot(b1n), ok2);
            r1 = r1 + 1;
        }
        System.out.printf("    … depois de %d rodadas: nada escolhido · %s%n", rounds - 1, acc.get(0));
        System.out.println();
        System.out.println("  na rede simulada (200 execuções, rede 5 ms + ~1 ms, timeout 40 ms; rodadas contadas até a escolha):");
        System.out.printf("  %-34s %12s %14s %14s %12s%n", "estratégia", "decidiram", "rodadas (méd)", "rodadas (máx)", "tempo p90");
        for (String mode : List.of("retentar já", "espera aleatória até 40 ms", "um líder: só P1 propõe")) {
            int decided = 0;
            List<Integer> rs = new ArrayList<>();
            List<Double> times = new ArrayList<>();
            for (int seed = 1; seed <= 200; seed++) {
                Net net = new Net(seed);
                net.jitterMs = 1;
                List<Acceptor> a5 = acceptors(5);
                Learner learner = new Learner(5);
                Proposer p1 = new Proposer("P1", 1, "X", net, a5, learner);
                Proposer p2 = new Proposer("P2", 2, "Y", net, a5, learner);
                for (Proposer p : List.of(p1, p2)) {
                    p.retry = mode.startsWith("espera") ? Proposer.Retry.RANDOM_BACKOFF : Proposer.Retry.IMMEDIATE;
                    p.timeoutMs = 40;
                }
                p1.start();
                if (!mode.startsWith("um líder")) p2.start();
                for (double t = 1; t <= 2_000 && learner.chosen.isEmpty(); t += 1) net.runUntil(t);
                if (!learner.chosen.isEmpty()) {
                    decided++;
                    times.add(learner.firstChosenAt);
                }
                rs.add(p1.rounds + p2.rounds);
            }
            times.sort(null);
            System.out.printf("  %-34s %9d/200 %14.1f %14d %10s%n", mode, decided,
                    rs.stream().mapToInt(Integer::intValue).average().orElse(0), rs.stream().mapToInt(Integer::intValue).max().orElse(0),
                    times.isEmpty() ? "—" : String.format("%.0f ms", times.get((int) (times.size() * 0.9))));
        }
        System.out.println("  » Paxos nunca escolhe dois valores, mas pode passar um tempo sem escolher nenhum: é o FLP na prática.");
        System.out.println("  » Com latência aleatória o duelo acaba terminando; a espera aleatória o encurta e um líder único o elimina.");
    }

    /** Maioria: 5 acceptors aguentam 2 fora. Com 3 fora, para, e volta quando um retorna. Perda de mensagens só atrasa. */
    static void scenario4_failures() {
        title("Cenário 4 — Falhas: com 5 acceptors (2f+1, f = 2)");
        for (int downCount : new int[]{0, 1, 2, 3}) {
            Net net = new Net(7);
            List<Acceptor> acc = acceptors(5);
            for (int i = 0; i < downCount; i++) net.setDown(acc.get(i).name, true);
            Learner learner = new Learner(5);
            Proposer p = new Proposer("P1", 1, "v", net, acc, learner);
            p.start();
            if (downCount == 3) net.after(1_000, () -> net.setDown("A1", false));
            net.runUntil(5_000);
            System.out.printf("  %d acceptor(es) fora%s: %s%n", downCount, downCount == 3 ? " (A1 volta em t=1 s)" : "",
                    learner.chosen.isEmpty() ? "nada escolhido" : String.format("escolhido em %.0f ms, %d rodada(s), %d mensagens", learner.firstChosenAt, p.rounds, net.messages));
        }
        for (double drop : new double[]{0.1, 0.3, 0.5}) {
            List<Double> t = new ArrayList<>();
            List<Integer> r = new ArrayList<>();
            int ok = 0;
            for (int seed = 1; seed <= 200; seed++) {
                Net net = new Net(seed);
                net.drop = drop;
                List<Acceptor> acc = acceptors(5);
                Learner learner = new Learner(5);
                Proposer p = new Proposer("P1", 1, "v", net, acc, learner);
                p.start();
                net.runUntil(5_000);
                if (!learner.chosen.isEmpty()) { ok++; t.add(learner.firstChosenAt); r.add(p.rounds); }
            }
            t.sort(null);
            System.out.printf("  %2.0f%% das mensagens perdidas (200 execuções): %d decidiram · rodadas médias %.2f · tempo p50 %.0f ms, p99 %.0f ms%n",
                    drop * 100, ok, r.stream().mapToInt(Integer::intValue).average().orElse(0), t.get(t.size() / 2), t.get((int) (t.size() * 0.99)));
        }
        System.out.println("  » Com 3 de 5 fora não há maioria: o proposer fica tentando, sem escolher nada errado. Disponibilidade cai, segurança não.");
    }

    /** Multi-Paxos: um líder estável pula a fase 1 e cada comando custa uma ida e volta. */
    static void scenario5_multiPaxos() {
        title("Cenário 5 — Um log de 200 comandos: Paxos por slot × Multi-Paxos com líder estável");
        System.out.printf("  %-36s %12s %16s %18s%n", "", "tempo total", "msgs/comando", "latência média");
        Object[][] rows = {{"Paxos por slot (2 idas e voltas)", MultiPaxos.Mode.PAXOS_PER_SLOT, 1},
                {"líder estável, 1 comando por vez", MultiPaxos.Mode.STABLE_LEADER, 1},
                {"líder estável, 20 em voo (pipeline)", MultiPaxos.Mode.STABLE_LEADER, 20}};
        for (Object[] row : rows) {
            MultiPaxos.Throughput t = MultiPaxos.run((MultiPaxos.Mode) row[1], 200, (int) row[2], 3);
            System.out.printf("  %-36s %9.0f ms %16.1f %15.1f ms%n", row[0], t.elapsedMs(), (double) t.messages() / t.commands(), t.meanLatencyMs());
        }
        System.out.println("  » A fase 1 do líder vale para todos os slots seguintes: cada comando passa a custar só accept/aceito.");
        System.out.println("  » Com pipeline, a vazão deixa de depender da latência; a latência de cada comando continua sendo uma ida e volta.");
    }

    /** Troca de líder: o log tem buracos, e o novo líder preenche com o que pode ter sido escolhido ou no-op. */
    static void scenario6_leaderChangeWithHoles() {
        title("Cenário 6 — Troca de líder com buracos no log");
        for (int variant = 0; variant < 2; variant++) {
            List<MultiPaxos.MultiAcceptor> acc = new ArrayList<>();
            for (int i = 1; i <= 5; i++) acc.add(new MultiPaxos.MultiAcceptor("A" + i));
            long b1 = 11;
            for (MultiPaxos.MultiAcceptor a : acc) a.prepare(b1, 1);
            for (MultiPaxos.MultiAcceptor a : acc) { a.accept(1, b1, "cmd-1"); a.accept(2, b1, "cmd-2"); }
            acc.get(0).accept(3, b1, "cmd-3");                                   // só A1 recebeu o slot 3
            for (int i = 0; i < 3; i++) acc.get(i).accept(5, b1, "cmd-5");       // slot 5: A1, A2, A3 (maioria: escolhido)
            if (variant == 0) {
                System.out.println("  líder L1 (1.1) envia os slots 1–5 e cai no meio:");
                System.out.println("    slot 1, 2: aceitos pelos 5 (escolhidos) · slot 3: só A1 · slot 4: ninguém · slot 5: A1, A2, A3 (escolhido)");
            }
            List<MultiPaxos.MultiAcceptor> quorum = variant == 0 ? List.of(acc.get(2), acc.get(3), acc.get(4)) : List.of(acc.get(0), acc.get(1), acc.get(2));
            System.out.println("  novo líder L2 (2.2) faz a fase 1 com " + quorum.stream().map(a -> a.name).toList() + " a partir do slot 3:");
            List<String> notes = new ArrayList<>();
            Map<Integer, String> plan = MultiPaxos.recover(quorum, 22, 3, 5, notes);
            notes.forEach(n -> System.out.println("    " + n));
            System.out.println("    log final: [cmd-1, cmd-2, " + String.join(", ", plan.values()) + "]");
        }
        System.out.println("  » O slot 5 (escolhido) aparece nas duas: qualquer maioria cruza com {A1, A2, A3}. O slot 3 não estava escolhido,");
        System.out.println("    então tanto faz virar cmd-3 ou no-op. No Raft não existe buraco: o líder eleito já tem tudo que foi commitado.");
    }

    /** Milhares de execuções aleatórias com perdas, atrasos e crashes: nenhum slot com dois valores, salvo nas versões quebradas. */
    static void scenario7_chaos() {
        title("Cenário 7 — Verificador de segurança sob caos (1.000 execuções por versão)");
        System.out.printf("  %-44s %12s %22s%n", "versão", "decidiram", "dois valores escolhidos");
        for (String variant : List.of("correta", "sem a regra (propõe o próprio valor)", "acceptor sem disco (esquece ao voltar)")) {
            int decided = 0, unsafe = 0;
            for (int seed = 1; seed <= 1_000; seed++) {
                Random r = new Random(seed * 31L);
                Net net = new Net(seed);
                net.drop = r.nextDouble() * 0.3;
                List<Acceptor> acc = acceptors(5);
                Learner learner = new Learner(5);
                String[] values = {"X", "Y", "Z"};
                for (int i = 0; i < 3; i++) {
                    Proposer p = new Proposer("P" + (i + 1), i + 1, values[i], net, acc, learner);
                    p.useRule = !variant.startsWith("sem a regra");
                    p.timeoutMs = 30 + r.nextInt(40);
                    net.after(r.nextDouble() * 60, p::start);
                }
                for (Acceptor a : acc) {
                    if (r.nextDouble() < 0.6) {
                        double at = r.nextDouble() * 200, dur = 20 + r.nextDouble() * 150;
                        net.after(at, () -> net.setDown(a.name, true));
                        net.after(at + dur, () -> {
                            if (variant.startsWith("acceptor sem disco")) a.amnesia();
                            net.setDown(a.name, false);
                        });
                    }
                }
                net.runUntil(3_000);
                if (!learner.chosen.isEmpty()) decided++;
                if (!learner.safe()) unsafe++;
            }
            System.out.printf("  %-44s %9d/1000 %22d%n", variant, decided, unsafe);
        }
        System.out.println("  3 proposers com valores diferentes, até 30% de perda, crashes aleatórios de acceptors, 3 s simulados por execução.");
        System.out.println("  » A versão correta nunca escolheu dois valores. As quebradas sim: tirar a regra, ou responder sem gravar em disco.");
    }

    // ---------- helpers ----------

    static List<Acceptor> acceptors(int n) {
        List<Acceptor> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) out.add(new Acceptor("A" + i));
        return out;
    }
}
