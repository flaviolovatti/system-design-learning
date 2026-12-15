package systemdesign.partitioning.replication;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.replication.Node.Mode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Demo de replicação líder-seguidor e atraso de réplica em 7 cenários.
 * Acompanhe a saída junto com docs/partitioning/27-leader-follower-replication.html.
 */
public class ReplicationDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_modes();
        scenario2_lag();
        scenario3_readYourWrites();
        scenario4_monotonicReads();
        scenario5_consistentPrefix();
        scenario6_failover();
        scenario7_readScaling();
    }

    // ---------------------------------------------------------------------------------------

    /** Latência de escrita e escritas confirmadas perdidas quando o líder morre, por modo. */
    static void scenario1_modes() {
        title("Cenário 1 — Assíncrona × semi-síncrona × síncrona (5.000 escritas/s; o líder morre em t=10 s)");
        System.out.println("  seguidores: zona-a (0,5 ms de ida), zona-b (2 ms), outra região (40 ms) · fsync local 1 ms");
        System.out.printf("  %-16s %12s %12s %14s %24s%n", "", "escrita p50", "escrita p99", "confirmadas", "confirmadas e PERDIDAS");
        for (Mode mode : Mode.values()) {
            Sim sim = new Sim(1);
            Node leader = new Node("líder", sim, 0);
            leader.leader = true;
            leader.mode = mode;
            List<Node> fs = List.of(new Node("zona-a", sim, 0.5), new Node("zona-b", sim, 2), new Node("região", sim, 40));
            leader.followers = new ArrayList<>(fs);
            List<Double> lat = new ArrayList<>();
            double t = 0;
            while (t < 10_000) {
                t += sim.exp(0.2);
                double start = t;
                sim.at(t, () -> leader.write("k" + sim.rng.nextInt(10_000), "v", lsn -> { if (lsn > 0) lat.add(sim.now - start); }));
            }
            sim.at(10_000, () -> leader.up = false);
            sim.runUntil(10_500);
            Node best = fs.stream().max((a, b) -> Long.compare(a.receivedLsn, b.receivedLsn)).orElseThrow();
            long lost = leader.ackedToClient.stream().filter(l -> l > best.receivedLsn).count();
            System.out.printf("  %-16s %9.2f ms %9.2f ms %14s %16s (promovido: %s)%n", label(mode), pct(lat, 50), pct(lat, 99),
                    fmt(leader.ackedToClient.size()), fmt(lost), best.name);
        }
        System.out.println("  » Assíncrona confirma no fsync local: o que ainda não tinha chegado a nenhum seguidor some no failover.");
        System.out.println("  » Semi-síncrona espera o seguidor mais rápido: cada escrita confirmada está em dois lugares.");
        System.out.println("  » Síncrona espera todos: a outra região (40 ms de ida) põe 80 ms em TODA escrita, e um seguidor fora trava o banco.");
    }

    // ---------------------------------------------------------------------------------------

    /** Montagem com seguidores sob carga (fila) e pausas ocasionais: o atraso de réplica de verdade. */
    record Lagged(Sim sim, Node leader, List<Node> followers) {
    }

    static Lagged laggedCluster(long seed, double durationMs) {
        Sim sim = new Sim(seed);
        Node leader = new Node("líder", sim, 0);
        leader.leader = true;
        List<Node> fs = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            Node f = new Node("réplica-" + i, sim, 0.5);
            f.serviceMs = () -> sim.exp(0.5);                       // aplica ~2.000 entradas/s
            fs.add(f);
        }
        leader.followers = new ArrayList<>(fs);
        // carga de fundo: 1.500 escritas/s (75% da capacidade de cada réplica); 10% delas no contador de comentários
        double t = 0;
        while (t < durationMs) {
            t += sim.exp(1000.0 / 1500);
            sim.at(t, () -> leader.write(sim.rng.nextInt(10) == 0 ? "post:1:comentarios" : "k" + sim.rng.nextInt(50_000), "v", null));
        }
        // cada réplica para de aplicar por 600 ms de vez em quando (consulta pesada, vacuum, checkpoint)
        for (Node f : fs) {
            double s = 2_000 + sim.rng.nextInt(8_000);
            while (s < durationMs) {
                f.stall(s, 600);
                s += 10_000 + sim.rng.nextInt(10_000);
            }
        }
        return new Lagged(sim, leader, fs);
    }

    static double lagMs(Node f, Node leader, double now) {
        long next = f.appliedLsn + 1;
        if (next > leader.lastLsn()) return 0;
        Double writtenAt = leader.appliedAt.get(next);
        return writtenAt == null ? 0 : now - writtenAt;
    }

    static void scenario2_lag() {
        title("Cenário 2 — Atraso de réplica: 1.500 escritas/s, réplicas a 75% da capacidade, pausas de 600 ms (60 s)");
        Lagged c = laggedCluster(7, 60_000);
        List<List<Double>> samples = new ArrayList<>();
        for (Node f : c.followers()) samples.add(new ArrayList<>());
        for (double t = 1_000; t < 60_000; t += 10) {
            double tt = t;
            c.sim().at(t, () -> {
                for (int i = 0; i < c.followers().size(); i++) samples.get(i).add(lagMs(c.followers().get(i), c.leader(), tt));
            });
        }
        c.sim().runUntil(60_000);
        System.out.printf("  %-10s %10s %10s %10s %12s%n", "", "p50", "p99", "máximo", "tempo > 100 ms");
        for (int i = 0; i < c.followers().size(); i++) {
            List<Double> s = samples.get(i);
            long over = s.stream().filter(x -> x > 100).count();
            System.out.printf("  %-10s %7.1f ms %7.1f ms %7.0f ms %11.1f%%%n", c.followers().get(i).name, pct(s, 50), pct(s, 99), Collections.max(s), 100.0 * over / s.size());
        }
        System.out.println("  » Quase sempre o atraso é de milissegundos. Mas numa pausa a fila acumula e a réplica fica centenas de ms para trás,");
        System.out.println("    e ainda precisa de um tempo para alcançar o líder, porque aplica só um pouco mais rápido do que ele escreve.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario3_readYourWrites() {
        title("Cenário 3 — Ler o que acabei de escrever: 2.000 usuários salvam o perfil e recarregam a página 50 ms depois");
        System.out.printf("  %-38s %14s %18s %22s%n", "", "viu o antigo", "foram ao líder", "espera extra p50 / p99");
        for (String strategy : List.of("réplica aleatória", "ler do líder por 1 s após escrever", "esperar a réplica chegar ao LSN")) {
            Lagged c = laggedCluster(7, 62_000);
            int[] stale = {0}, onLeader = {0};
            List<Double> waits = new ArrayList<>();
            for (int u = 0; u < 2_000; u++) {
                String key = "perfil:u" + u;
                double t = 1_000 + c.sim().rng.nextDouble() * 59_000;
                c.sim().at(t, () -> c.leader().write(key, "novo", lsn -> c.sim().after(50, () -> {
                    Node replica = c.followers().get(c.sim().rng.nextInt(3));
                    switch (strategy) {
                        case "réplica aleatória" -> { if (replica.read(key).lsn() < lsn) stale[0]++; }
                        case "ler do líder por 1 s após escrever" -> onLeader[0]++;
                        default -> waitFor(c, replica, lsn, c.sim().now, waits, onLeader);
                    }
                })));
            }
            c.sim().runUntil(62_000);
            String wait = strategy.startsWith("esperar") ? String.format("%.1f / %.1f ms", pct(waits, 50), pct(waits, 99)) : "—";
            System.out.printf("  %-38s %13.1f%% %18s %22s%n", strategy, 100.0 * stale[0] / 2_000, fmt(onLeader[0]), wait);
        }
        System.out.println("  » A maioria das réplicas já aplicou a escrita 50 ms depois; as que não aplicaram estão numa pausa ou alcançando o líder.");
        System.out.println("  » Ler do líder resolve, mas manda para ele toda leitura logo após uma escrita.");
        System.out.println("  » Esperar o LSN: a escrita devolve a posição no log; a leitura espera a réplica chegar nela (ou cai no líder após 500 ms).");
    }

    /** Espera a réplica aplicar {@code lsn}, checando a cada 1 ms; depois de 500 ms, desiste e lê do líder. */
    static void waitFor(Lagged c, Node replica, long lsn, double startedAt, List<Double> waits, int[] fallbacks) {
        if (replica.appliedLsn >= lsn) {
            waits.add(c.sim().now - startedAt);
            return;
        }
        if (c.sim().now - startedAt > 500) {
            fallbacks[0]++;
            waits.add(c.sim().now - startedAt);
            return;
        }
        c.sim().after(1, () -> waitFor(c, replica, lsn, startedAt, waits, fallbacks));
    }

    // ---------------------------------------------------------------------------------------

    static void scenario4_monotonicReads() {
        title("Cenário 4 — Leituras monotônicas: 5.000 usuários recarregam os comentários duas vezes, com 100 ms entre elas");
        System.out.printf("  %-36s %22s%n", "", "voltaram no tempo");
        for (boolean sticky : new boolean[]{false, true}) {
            Lagged c = laggedCluster(9, 62_000);
            int[] backwards = {0};
            for (int u = 0; u < 5_000; u++) {
                int user = u;
                double t = 1_000 + c.sim().rng.nextDouble() * 59_000;
                c.sim().at(t, () -> {
                    Node r1 = sticky ? c.followers().get(user % 3) : c.followers().get(c.sim().rng.nextInt(3));
                    long first = r1.read("post:1:comentarios").lsn();
                    c.sim().after(100, () -> {
                        Node r2 = sticky ? c.followers().get(user % 3) : c.followers().get(c.sim().rng.nextInt(3));
                        if (r2.read("post:1:comentarios").lsn() < first) backwards[0]++;
                    });
                });
            }
            c.sim().runUntil(62_000);
            System.out.printf("  %-36s %13s (%.2f%%)%n", sticky ? "réplica fixa por usuário (hash)" : "réplica aleatória a cada leitura", fmt(backwards[0]), 100.0 * backwards[0] / 5_000);
        }
        System.out.println("  » Trocar de réplica entre duas leituras pode cair numa mais atrasada: um comentário aparece e some.");
        System.out.println("  » Fixar a réplica por usuário garante que cada um só anda para frente (até aquela réplica cair).");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario5_consistentPrefix() {
        title("Cenário 5 — Prefixo consistente: pergunta numa partição, resposta em outra (500 conversas)");
        for (boolean samePartition : new boolean[]{false, true}) {
            Lagged a = laggedCluster(11, 62_000);
            Sim sim = a.sim();
            Lagged pb = samePartition ? a : laggedClusterOn(sim, 12, 62_000);   // partição B no mesmo relógio
            List<double[]> pairs = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                int n = i;
                double t = 1_000 + sim.rng.nextDouble() * 59_000;
                sim.at(t, () -> a.leader().write("pergunta:" + n, "quanto custa?", qLsn ->
                        sim.after(20, () -> pb.leader().write("resposta:" + n, "R$ 10", rLsn -> pairs.add(new double[]{qLsn, rLsn})))));
            }
            sim.runUntil(62_000);
            Node qf = a.followers().get(0), rf = pb.followers().get(0);
            int anomalies = 0;
            double worst = 0;
            for (double[] p : pairs) {
                Double qAt = qf.appliedAt.get((long) p[0]), rAt = rf.appliedAt.get((long) p[1]);
                if (qAt != null && rAt != null && rAt < qAt) {
                    anomalies++;
                    worst = Math.max(worst, qAt - rAt);
                }
            }
            System.out.printf("  %-40s resposta visível antes da pergunta em %3d de %d (pior janela %.0f ms)%n",
                    samePartition ? "pergunta e resposta na MESMA partição:" : "pergunta na partição A, resposta na B:", anomalies, pairs.size(), worst);
        }
        System.out.println("  » Cada partição tem o seu log e o seu atraso. Quem lê as réplicas pode ver a resposta antes da pergunta.");
        System.out.println("  » Dentro de um log só, a ordem é garantida. Coisas com relação de causa devem ir para a mesma partição.");
    }

    /** Uma segunda partição no mesmo simulador (mesmo relógio). */
    static Lagged laggedClusterOn(Sim sim, long seed, double durationMs) {
        java.util.Random r = new java.util.Random(seed);
        Node leader = new Node("líder-B", sim, 0);
        leader.leader = true;
        List<Node> fs = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            Node f = new Node("B-réplica-" + i, sim, 0.5);
            f.serviceMs = () -> -0.5 * Math.log(1 - r.nextDouble());
            fs.add(f);
        }
        leader.followers = new ArrayList<>(fs);
        double t = 0;
        while (t < durationMs) {
            t += -(1000.0 / 1500) * Math.log(1 - r.nextDouble());
            sim.at(t, () -> leader.write("k" + r.nextInt(50_000), "v", null));
        }
        for (Node f : fs) {
            double s = 2_000 + r.nextInt(8_000);
            while (s < durationMs) {
                f.stall(s, 600);
                s += 10_000 + r.nextInt(10_000);
            }
        }
        return new Lagged(sim, leader, fs);
    }

    // ---------------------------------------------------------------------------------------

    static void scenario6_failover() {
        title("Cenário 6 — Failover: o líder morre em t=20 s; heartbeat a cada 1 s, timeout de 5 s; o antigo volta em t=40 s");
        System.out.printf("  %-34s %16s %16s %26s%n", "", "escritas falhas", "confirmadas e", "líder antigo de volta:");
        System.out.printf("  %-34s %16s %16s %26s%n", "", "até promover", "perdidas", "confirmou / réplicas aplicaram");
        record Variant(String label, Mode mode, boolean fencing) {
        }
        for (Variant v : List.of(new Variant("assíncrona, sem época", Mode.ASYNC, false), new Variant("assíncrona, réplicas checam época", Mode.ASYNC, true),
                new Variant("semi-síncrona + época", Mode.SEMI_SYNC, true))) {
            Sim sim = new Sim(3);
            Node old = new Node("líder", sim, 0);
            old.leader = true;
            old.mode = v.mode();
            Node f1 = new Node("réplica-1", sim, 2), f2 = new Node("réplica-2", sim, 2);
            f1.fencing = v.fencing();
            f2.fencing = v.fencing();
            old.followers = new ArrayList<>(List.of(f1, f2));
            Node[] current = {old};
            int[] failed = {0};
            double t = 0;
            while (t < 40_000) {
                t += sim.exp(1.0);                                   // 1.000 escritas/s de clientes que seguem o líder atual
                sim.at(t, () -> current[0].write("k" + sim.rng.nextInt(10_000), "v", lsn -> { if (lsn < 0) failed[0]++; }));
            }
            sim.at(20_000, () -> old.up = false);
            double[] lastHeartbeat = {0};
            for (double h = 0; h < 40_000; h += 1_000) {
                double hh = h;
                sim.at(h, () -> { if (old.up) lastHeartbeat[0] = hh; });
            }
            long[] lost = {0};
            double[] promotedAt = {0};
            for (double check = 1_000; check < 40_000; check += 1_000) {
                double cc = check;
                sim.at(check + 1, () -> {
                    if (promotedAt[0] == 0 && cc - lastHeartbeat[0] > 5_000) {
                        Node best = f1.receivedLsn >= f2.receivedLsn ? f1 : f2;
                        Node other = best == f1 ? f2 : f1;
                        best.promote(List.of(other));
                        best.mode = v.mode();
                        current[0] = best;
                        promotedAt[0] = cc;
                        lost[0] = old.ackedToClient.stream().filter(l -> l > best.receivedLsn).count();
                    }
                });
            }
            // em t=40 s o antigo volta achando que ainda é líder (época 1) e um cliente com DNS velho escreve nele por 5 s
            sim.runUntil(40_000);
            old.up = true;
            Node oldRef = old;
            long appliedBefore = f1.log.stream().filter(e -> e.epoch() == 1).count() + f2.log.stream().filter(e -> e.epoch() == 1).count();
            int[] staleAcked = {0};
            for (double s = 40_000; s < 45_000; s += 10) {
                sim.at(s, () -> oldRef.write("k" + sim.rng.nextInt(10_000), "velho", lsn -> { if (lsn > 0) staleAcked[0]++; }));
            }
            sim.runUntil(46_000);
            long appliedAfter = f1.log.stream().filter(e -> e.epoch() == 1).count() + f2.log.stream().filter(e -> e.epoch() == 1).count();
            System.out.printf("  %-34s %16s %16s %15s / %s%n", v.label(), fmt(failed[0]), fmt(lost[0]), fmt(staleAcked[0]) + " de 500", fmt(appliedAfter - appliedBefore) + " entradas");
        }
        System.out.println("  » Do crash à promoção (~5 s de timeout do heartbeat), nenhuma escrita é aceita: o failover custa disponibilidade.");
        System.out.println("  » Assíncrona perde o que estava a caminho; semi-síncrona promove quem já tem tudo o que foi confirmado.");
        System.out.println("  » O líder antigo que volta é o perigo: sem época, as réplicas obedecem a dois líderes (split brain).");
        System.out.println("    Checar a época nas réplicas não basta se o líder confirma sozinho; com semi-síncrona, ele precisa de uma réplica, e nenhuma aceita.");
    }

    // ---------------------------------------------------------------------------------------

    static void scenario7_readScaling() {
        title("Cenário 7 — Escalar leitura: cada réplica aplica TODAS as escritas (capacidade de aplicar: 5.000 entradas/s, 60 s)");
        System.out.printf("  %-20s %20s %22s%n", "escritas/s no líder", "atraso no fim (entradas)", "atraso no fim (tempo)");
        for (int rate : new int[]{2_500, 4_500, 4_900, 5_100, 6_000}) {
            Sim sim = new Sim(5);
            Node leader = new Node("líder", sim, 0);
            leader.leader = true;
            Node f = new Node("réplica", sim, 0.5);
            f.serviceMs = () -> 0.2;
            leader.followers = new ArrayList<>(List.of(f));
            double t = 0;
            while (t < 60_000) {
                t += sim.exp(1000.0 / rate);
                sim.at(t, () -> leader.write("k" + sim.rng.nextInt(50_000), "v", null));
            }
            sim.runUntil(60_000);
            long entries = leader.lastLsn() - f.appliedLsn;
            System.out.printf("  %-20s %20s %19.1f s%n", fmt(rate), fmt(entries), lagMs(f, leader, 60_000) / 1000);
        }
        System.out.println("  » Réplicas multiplicam a capacidade de LEITURA, não a de escrita: cada uma repete todas as escritas do líder.");
        System.out.println("  » Perto do limite, o atraso cresce sem parar. Mais réplicas não ajudam; é preciso particionar as escritas (sharding).");
    }

    // ---------- helpers ----------

    static String label(Mode m) {
        return switch (m) {
            case ASYNC -> "assíncrona";
            case SEMI_SYNC -> "semi-síncrona";
            case SYNC -> "síncrona";
        };
    }

    static double pct(List<Double> xs, double p) {
        if (xs.isEmpty()) return Double.NaN;
        List<Double> s = new ArrayList<>(xs);
        Collections.sort(s);
        return s.get(Math.min(s.size() - 1, (int) Math.floor(p / 100 * s.size())));
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
