package systemdesign.partitioning.raft;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Demo do Raft em 6 cenários, sobre uma rede simulada determinística.
 * Acompanhe a saída junto com docs/partitioning/11-raft-consensus.html.
 */
public class RaftDemo {

    private static final List<String> IDS = List.of("A", "B", "C", "D", "E");
    private static final java.util.function.Consumer<String> PRINT = s -> System.out.println("    " + s);
    private static final java.util.function.Consumer<String> SILENT = s -> {};

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_election();
        scenario2_replication();
        scenario3_leaderCrash();
        scenario4_partition();
        scenario5_randomizedTimeouts();
        scenario6_chaos();
    }

    /** 5 nós começam como followers. Quem estoura o timeout primeiro pede votos. */
    static void scenario1_election() {
        title("Cenário 1 — Eleição de líder (5 nós, timeout aleatório entre 150 e 300 ms)");
        Cluster c = new Cluster(IDS, Cluster.defaultConfig(), 3, PRINT);
        double t = c.awaitLeader(2000);
        System.out.printf("  Líder eleito em t=%,.0f ms. Nenhum nó tinha dados: qualquer um podia ganhar, e ganhou quem acordou primeiro.%n", t);
    }

    /** Três comandos: replicação, commit pela maioria e aplicação na máquina de estados. */
    static void scenario2_replication() {
        title("Cenário 2 — Replicação de log e commit");
        Cluster c = new Cluster(IDS, Cluster.defaultConfig(), 3, SILENT);
        c.awaitLeader(2000);
        c.run(100);
        RaftNode l = c.leader();
        System.out.printf("  Líder: %s (termo %d). Cliente envia x=1, y=2, x=3.%n", l.id(), l.term());
        c.submit("x=1");
        c.submit("y=2");
        c.submit("x=3");
        System.out.println("  Logo após o envio (o líder anexou; ninguém confirmou ainda):");
        System.out.print(c.describe());
        c.run(40);
        System.out.println("  40 ms depois (replicado na maioria → commitado; o próximo heartbeat leva o commit aos followers):");
        System.out.print(c.describe());
        c.run(60);
        System.out.println("  Mais 60 ms (o heartbeat levou commitIndex = 4): máquina de estados em cada nó:");
        c.nodes.values().forEach(n -> System.out.printf("    %s commit %d · %s%n", n.id(), n.commitIndex(), n.state()));
        System.out.println("  » A entrada 1 é o \"noop\" que todo líder grava ao ser eleito (explicação no doc).");
    }

    /** O líder cai: quanto tempo o cluster fica sem aceitar escritas? */
    static void scenario3_leaderCrash() {
        title("Cenário 3 — O líder cai");
        Cluster c = new Cluster(IDS, Cluster.defaultConfig(), 5, SILENT);
        c.awaitLeader(2000);
        c.submit("estoque=10");
        c.run(100);
        RaftNode old = c.leader();
        System.out.printf("  Líder %s (termo %d) commitou estoque=10. Agora ele cai.%n", old.id(), old.term());
        double crashAt = c.net.now();
        old.crash();
        int rejected = 0;
        double newLeaderAt = -1;
        while (c.net.now() < crashAt + 2000) {                     // cliente tenta escrever a cada 10 ms
            if (c.leader() == null && c.submit("estoque=9") < 0) rejected++;
            if (c.leader() != null) { newLeaderAt = c.net.now(); break; }
            c.run(10);
        }
        RaftNode nl = c.leader();
        System.out.printf("  Novo líder: %s (termo %d), %,.0f ms depois do crash. Nesse intervalo, %d tentativas de escrita sem líder.%n",
                nl.id(), nl.term(), newLeaderAt - crashAt, rejected);
        c.submit("estoque=9");
        c.run(100);
        System.out.printf("  %s volta e recebe do novo líder o que perdeu:%n", old.id());
        old.recover();
        c.run(200);
        System.out.print(c.describe());
        System.out.println("  » A indisponibilidade é o tempo de detectar a falta de heartbeats (o timeout) mais uma eleição.");
        System.out.println("    Nada commitado se perdeu: o novo líder precisava ter o log em dia para ganhar os votos.");
    }

    /** Partição 2 × 3 com o líder do lado menor: sem split brain. */
    static void scenario4_partition() {
        title("Cenário 4 — Partição de rede: o líder fica do lado da minoria");
        Cluster c = new Cluster(IDS, Cluster.defaultConfig(), 8, PRINT);
        c.awaitLeader(2000);
        c.submit("saldo=100");
        c.run(100);
        RaftNode old = c.leader();
        String buddy = IDS.stream().filter(x -> !x.equals(old.id())).findFirst().orElseThrow();
        // TreeSet: ordem de iteração fixa (Set.of muda a ordem a cada execução da JVM)
        Set<String> minority = new java.util.TreeSet<>(List.of(old.id(), buddy));
        Set<String> majority = IDS.stream().filter(x -> !minority.contains(x)).collect(Collectors.toCollection(java.util.TreeSet::new));
        System.out.printf("%n  saldo=100 commitado. A rede se parte em %s (com o líder %s) e %s.%n", minority, old.id(), majority);
        c.net.partition(minority, majority);
        int idx = old.submit("saldo=0");
        System.out.printf("  Um cliente do lado menor manda saldo=0 para %s: entra no log (índice %d), mas só 2 de 5 o têm.%n", old.id(), idx);
        c.run(800);
        RaftNode nl = c.leader();
        System.out.printf("  Do lado maior, %s foi eleito no termo %d. Um cliente manda saldo=50.%n", nl.id(), nl.term());
        nl.submit("saldo=50");
        c.run(200);
        System.out.println("  Estado durante a partição:");
        System.out.print(c.describe());
        System.out.printf("  » %s ainda se acha líder (termo antigo), mas não consegue commitar nada: não tem maioria.%n", old.id());
        System.out.println();
        System.out.println("  A rede volta:");
        c.net.heal();
        c.run(300);
        System.out.print(c.describe());
        System.out.println("  Máquina de estados: " + c.nodes.values().stream().map(n -> n.id() + n.state()).collect(Collectors.joining(" ")));
        System.out.println("  » saldo=0 nunca foi commitado (o cliente nunca recebeu confirmação), então ser apagado é seguro.");
    }

    /** Timeout fixo × aleatório: por que o Raft sorteia o timeout. */
    static void scenario5_randomizedTimeouts() {
        title("Cenário 5 — Timeout fixo × aleatório (300 clusters de 5 nós cada)");
        record Variant(String name, RaftNode.Config cfg) {}
        List<Variant> variants = List.of(
                new Variant("fixo: 150 ms", new RaftNode.Config(150, 150, 50)),
                new Variant("aleatório: 150–155 ms", new RaftNode.Config(150, 155, 50)),
                new Variant("aleatório: 150–300 ms", new RaftNode.Config(150, 300, 50)));
        System.out.printf("  %-24s | %-22s | %-18s | %s%n", "timeout", "líder em até 3 s", "tempo médio", "termos até o 1º líder (média)");
        for (Variant v : variants) {
            int elected = 0;
            double sumTime = 0, sumTerms = 0;
            for (int trial = 0; trial < 300; trial++) {
                Cluster c = new Cluster(IDS, v.cfg(), 1000 + trial, SILENT);
                double t = c.awaitLeader(3000);
                if (t >= 0) {
                    elected++;
                    sumTime += t;
                    sumTerms += c.leader().term();
                }
            }
            System.out.printf("  %-24s | %3d / 300 (%5.1f%%)     | %-18s | %s%n", v.name(), elected, 100.0 * elected / 300,
                    elected == 0 ? "—" : String.format("%,.0f ms", sumTime / elected),
                    elected == 0 ? "—" : String.format("%.2f", sumTerms / elected));
        }
        System.out.print("""
                » Com timeout fixo, todos acordam no mesmo instante, todos votam em si mesmos e ninguém ganha.
                  Na próxima rodada, de novo. O cluster fica para sempre sem líder (livelock).
                » Uma janela estreita (5 ms, menor que o atraso da rede) ainda gera muitos empates.
                » Com a janela do artigo (150–300 ms), quase sempre um nó acorda bem antes dos outros e ganha
                  na primeira rodada.
                """.indent(2));
    }

    /** Falhas aleatórias por 60 s: as garantias de segurança se mantêm? */
    static void scenario6_chaos() {
        title("Cenário 6 — Caos: 60 s com crashes, partições e 5% de mensagens perdidas");
        Cluster c = new Cluster(IDS, Cluster.defaultConfig(), 42, SILENT);
        c.net.dropRate = 0.05;
        Random rng = new Random(7);
        int crashes = 0, partitions = 0, accepted = 0, seq = 0;
        RaftNode known = null;
        double end = 60_000;
        while (c.net.now() < end) {
            double r = rng.nextDouble();
            if (r < 0.06) {
                List<RaftNode> up = c.nodes.values().stream().filter(RaftNode::isUp).toList();
                if (up.size() > 1) { up.get(rng.nextInt(up.size())).crash(); crashes++; }
            } else if (r < 0.12) {
                List<RaftNode> down = c.nodes.values().stream().filter(n -> !n.isUp()).toList();
                if (!down.isEmpty()) down.get(rng.nextInt(down.size())).recover();
            } else if (r < 0.24) {
                List<String> shuffled = new ArrayList<>(IDS);
                java.util.Collections.shuffle(shuffled, rng);
                int cut = 1 + rng.nextInt(4);
                c.net.partition(Set.copyOf(shuffled.subList(0, cut)), Set.copyOf(shuffled.subList(cut, 5)));
                partitions++;
            } else if (r < 0.30) {
                c.net.heal();
            }
            for (int i = 0; i < 10; i++) {                              // cliente: 1 comando a cada 20 ms
                // Como um cliente real: fala com o último líder que conhece; só procura outro se for recusado.
                String cmd = "k" + (seq % 20) + "=" + seq;
                if (known == null || known.submit(cmd) < 0) {
                    known = c.leader();
                    if (known != null && known.submit(cmd) > 0) accepted++;
                } else {
                    accepted++;
                }
                seq++;
                c.run(20);
            }
        }
        c.net.heal();
        c.nodes.values().stream().filter(n -> !n.isUp()).forEach(RaftNode::recover);
        c.net.dropRate = 0;
        c.run(3000);
        c.submit("fim=1");
        c.run(500);

        List<String> problems = new ArrayList<>(c.violations);
        problems.addAll(c.checkLogMatching());
        long distinctStates = c.nodes.values().stream().map(RaftNode::state).distinct().count();
        long distinctCommit = c.nodes.values().stream().map(RaftNode::commitIndex).distinct().count();
        System.out.printf("  %d crashes, %d partições, %d eleições de líder, termo final %d%n",
                crashes, partitions, c.leaderElections, c.leader().term());
        RaftNode fin = c.leader();
        long committedClient = fin.log().subList(0, fin.commitIndex()).stream().filter(e -> e.command().startsWith("k")).count();
        System.out.printf("  %,d comandos aceitos por algum líder → %,d commitados, %,d descartados (aceitos por líderes sem maioria)%n",
                accepted, committedClient, accepted - committedClient);
        System.out.printf("  Disponibilidade: o cluster aceitou %,d de %,d tentativas do cliente (%.0f%%)%n", accepted, seq, 100.0 * accepted / seq);
        System.out.printf("  Mensagens: %,d enviadas, %,d entregues%n", c.net.sent, c.net.delivered);
        System.out.printf("  Violações de segurança: %d%s%n", problems.size(), problems.isEmpty() ? "" : " → " + problems);
        System.out.printf("  Depois de curar a rede: os 5 nós com o mesmo commit? %s · mesma máquina de estados? %s%n",
                distinctCommit == 1 ? "sim" : "NÃO", distinctStates == 1 ? "sim" : "NÃO");
        System.out.print("""
                » Aceito não é commitado: comandos aceitos por líderes isolados foram descartados, e os clientes
                  deles nunca receberam confirmação. O que foi commitado nunca mudou nem sumiu.
                » Disponibilidade baixa é o preço da segurança: sem maioria conectada, ninguém aceita escritas.
                » O termo foi muito além do número de líderes eleitos: um nó isolado não ouve heartbeats,
                  vira candidato, perde por falta de votos e tenta de novo, inflando o próprio termo. Quando
                  volta, esse termo alto derruba o líder saudável. A extensão PreVote (tese do Ongaro, §9.6)
                  resolve: antes de incrementar o termo, o nó pergunta se ganharia, e só concorre se a maioria
                  disser que sim.
                """.indent(2));
    }
}
