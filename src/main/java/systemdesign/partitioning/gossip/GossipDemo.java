package systemdesign.partitioning.gossip;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Demo de gossip e detecção de falhas em 6 cenários.
 * Acompanhe a saída junto com docs/partitioning/19-gossip.html.
 */
public class GossipDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_epidemic();
        scenario2_join();
        scenario3_crashDetection();
        scenario4_falsePositives();
        scenario5_threshold();
        scenario6_partition();
    }

    /** Quantas rodadas até todos saberem: cresce com log N. */
    static void scenario1_epidemic() {
        title("Cenário 1 — Propagação epidêmica: rodadas até TODOS os N nós saberem (média de 50 execuções)");
        System.out.printf("  %7s %12s %14s %16s %14s %14s%n", "N", "push, f=1", "teoria f=1", "push-pull, f=1", "push, f=3", "msgs/nó (pp)");
        for (int n : new int[]{16, 128, 1024, 8192}) {
            Epidemic.Result push = Epidemic.spread(n, 1, false, 50, 1);
            Epidemic.Result pp = Epidemic.spread(n, 1, true, 50, 2);
            Epidemic.Result f3 = Epidemic.spread(n, 3, false, 50, 3);
            System.out.printf("  %7s %12.1f %14.1f %16.1f %14.1f %14.1f%n", fmt(n), push.rounds(), Epidemic.pittel(n), pp.rounds(), f3.rounds(), pp.messagesPerNode());
        }
        System.out.println("  » De 16 para 8.192 nós (512x), o número de rodadas só dobra ou triplica: cresce com log N.");
        System.out.println("  » Cada nó manda poucas mensagens por rodada, não importa o tamanho do cluster. Não há nó central para cair.");
        System.out.println("  » Push-pull termina mais rápido: os últimos que faltam vão buscar a notícia em vez de esperar ser sorteados.");
    }

    /** Um nó novo só conhece um seed. Em segundos, todos sabem dele e ele sabe de todos. */
    static void scenario2_join() {
        title("Cenário 2 — Entrada no cluster: o nó 9 liga conhecendo só o seed (nó 1)");
        GossipCluster c = GossipCluster.established(8, new FailureDetector.PhiAccrual(8), 11);
        c.runUntil(10_000);
        GossipNode nine = c.addNode(9, 1);
        Map<Integer, Long> learnedAt = new TreeMap<>();
        long[] nineKnowsAll = {-1};
        for (long t = 10_000; t <= 20_000; t += 50) {
            long tt = t;
            c.at(t, () -> {
                for (GossipNode n : c.nodes.values()) if (n.id != 9 && n.members.containsKey(9)) learnedAt.putIfAbsent(n.id, tt);
                if (nineKnowsAll[0] < 0 && nine.members.size() == 8) nineKnowsAll[0] = tt;
            });
        }
        c.runUntil(20_000);
        System.out.println("  t=10,0 s  nó 9 liga; conhece: [1]");
        List<Map.Entry<Integer, Long>> order = new ArrayList<>(learnedAt.entrySet());
        order.sort(Map.Entry.comparingByValue());
        for (Map.Entry<Integer, Long> e : order) System.out.printf("  t=%4.1f s  nó %d fica sabendo do nó 9%n", e.getValue() / 1000.0, e.getKey());
        System.out.printf("  nó 9 conhece os 8 membros em t=%.1f s · todos os 8 conhecem o nó 9 em t=%.1f s%n",
                nineKnowsAll[0] / 1000.0, Collections.max(learnedAt.values()) / 1000.0);
        System.out.println("  » Ninguém anunciou a entrada para todo mundo: o nó 9 falou com o seed, e a notícia se espalhou como as outras.");
    }

    /** Crash do nó 5: quanto tempo até cada nó perceber, com timeout fixo e com phi accrual. */
    static void scenario3_crashDetection() {
        title("Cenário 3 — Crash do nó 5 em t=60 s (16 nós): quando cada um percebe?");
        System.out.printf("  %-14s %10s %10s %10s %12s%n", "detector", "primeiro", "mediana", "último", "perceberam");
        List<double[]> trace = null;
        for (FailureDetector fd : List.of(new FailureDetector.FixedTimeout(5_000), new FailureDetector.PhiAccrual(8))) {
            GossipCluster c = GossipCluster.established(16, fd, 21);
            c.crashAt(60_000, 5);
            if (fd instanceof FailureDetector.PhiAccrual) trace = c.traceLevel(1, 5, 50_000, 92_000, 1_000);
            c.runUntil(120_000);
            List<Long> d = detectionDelays(c, 5, 60_000);
            System.out.printf("  %-14s %9.1fs %9.1fs %9.1fs %9d/15%n", fd.name(), d.get(0) / 1000.0, d.get(d.size() / 2) / 1000.0, d.get(d.size() - 1) / 1000.0, d.size());
        }
        System.out.println();
        System.out.println("  φ que o nó 1 calcula para o nó 5 (limiar 8):");
        for (double[] p : trace) {
            if (((long) p[0] / 1000) % 2 != 0) continue;
            int bar = (int) Math.min(40, Math.round(p[1] * 4));
            System.out.printf("    t=%3.0f s  φ=%5.2f  média entre heartbeats %4.0f ms  %s%s%n", p[0] / 1000, p[1], p[2], "█".repeat(bar), p[1] > 8 ? "  ← DOWN" : "");
        }
        System.out.println("  » Antes do crash, φ oscila abaixo de 1: notícia nova do nó 5 chega a cada ~1,5 s.");
        System.out.println("  » Depois, cresce em linha reta (Δt / média) até passar de 8, ~18 médias depois da última notícia.");
    }

    /** Pausa de GC e um nó com rede ruim: o timeout fixo acusa nós vivos; o phi se ajusta a cada par. */
    static void scenario4_falsePositives() {
        title("Cenário 4 — Falsos positivos: nós VIVOS acusados de mortos (16 nós, 10 minutos)");
        System.out.printf("  %-14s %32s %26s%n", "detector", "pausa de GC de 8 s no nó 7", "nó 12 com 70% de perda");
        for (FailureDetector fd : List.of(new FailureDetector.FixedTimeout(5_000), new FailureDetector.FixedTimeout(10_000), new FailureDetector.PhiAccrual(8))) {
            GossipCluster gc = GossipCluster.established(16, fd, 31);
            gc.pauseAt(60_000, 7, 8_000);
            gc.runUntil(600_000);
            GossipCluster lossy = GossipCluster.established(16, fd, 32);
            lossy.extraLoss.put(12, 0.7);
            lossy.runUntil(600_000);
            long lossyFp = lossy.suspicions.stream().filter(s -> s.target() == 12).count();
            long by7 = gc.suspicions.stream().filter(s -> s.targetAlive() && s.observer() == 7).count();
            long of7 = gc.suspicions.stream().filter(s -> s.targetAlive() && s.target() == 7).count();
            System.out.printf("  %-14s %13s %18s %16d acusações%n", fd.name(), of7 + (of7 == 1 ? " acusa o 7" : " acusam o 7"), "o 7 acusa " + by7, lossyFp);
        }
        GossipCluster probe = GossipCluster.established(16, new FailureDetector.PhiAccrual(8), 32);
        probe.extraLoss.put(12, 0.7);
        List<double[]> t12 = probe.traceLevel(1, 12, 599_000, 599_000, 1);
        List<double[]> t2 = probe.traceLevel(1, 2, 599_000, 599_000, 1);
        probe.runUntil(600_000);
        System.out.printf("  média entre notícias vista pelo nó 1: do nó 2 = %.0f ms · do nó 12 = %.0f ms%n", t2.get(0)[2], t12.get(0)[2]);
        System.out.println("  » A pausa de 8 s passa do timeout de 5 s: os 15 nós acusam o 7, que volta sozinho logo depois.");
        System.out.println("    E o 7, ao acordar, acusa os 15: para ele, ninguém deu notícia por 8 s. Quem congelou foi ele, não os outros.");
        System.out.println("  » O nó 12 manda notícias de forma irregular. O timeout fixo usa a mesma régua para todos;");
        System.out.println("    o phi aprendeu que, para o nó 12, um intervalo maior é normal, e só acusa quando é raro PARA ELE.");
    }

    /** O limiar é o botão: detectar rápido × acusar inocentes. */
    static void scenario5_threshold() {
        title("Cenário 5 — Escolhendo o limiar (16 nós, 5% de perda, nó 3 com 40% de perda, crash do nó 9 em t=300 s)");
        System.out.printf("  %-14s %22s %22s%n", "detector", "acusações de vivos", "detecção do crash");
        List<FailureDetector> fds = List.of(new FailureDetector.FixedTimeout(2_000), new FailureDetector.FixedTimeout(5_000), new FailureDetector.FixedTimeout(10_000),
                new FailureDetector.PhiAccrual(1), new FailureDetector.PhiAccrual(2), new FailureDetector.PhiAccrual(4), new FailureDetector.PhiAccrual(8), new FailureDetector.PhiAccrual(12));
        for (FailureDetector fd : fds) {
            GossipCluster c = GossipCluster.established(16, fd, 41);
            c.loss = 0.05;
            c.extraLoss.put(3, 0.4);
            c.crashAt(300_000, 9);
            c.runUntil(600_000);
            List<Long> d = detectionDelays(c, 9, 300_000);
            double median = d.isEmpty() ? Double.NaN : d.get(d.size() / 2) / 1000.0;
            System.out.printf("  %-14s %22s %20.1f s%n", fd.name(), fmt(c.falsePositives()), median);
        }
        System.out.println("  detecção = mediana, entre os 15 observadores, do tempo entre o crash e marcar o nó 9 como DOWN");
        System.out.println("  » Não existe limiar que detecte em 1 s sem acusar ninguém: numa rede assíncrona, lento e morto parecem iguais.");
        System.out.println("  » Aqui um timeout fixo de 10 s vai bem. Mas no cenário 4 o mesmo timeout acusou 33 vezes o nó com 70% de perda:");
        System.out.println("    um tempo fixo serve para o par típico. O phi traduz o limiar (uma probabilidade) num tempo diferente para cada par.");
        System.out.println("  » φ = 8 é conservador (~18 médias, 30 s aqui): é o padrão do Cassandra (phi_convict_threshold), que prefere demorar a acusar.");
    }

    /** Partição: cada lado acha que o outro morreu. Gossip detecta; não decide quem está certo. */
    static void scenario6_partition() {
        title("Cenário 6 — Partição de rede: {1..5} | {6..8} de t=30 s a t=90 s");
        GossipCluster c = GossipCluster.established(8, new FailureDetector.PhiAccrual(8), 51);
        c.partitionAt(30_000, List.of(List.of(1, 2, 3, 4, 5), List.of(6, 7, 8)));
        c.healAt(90_000);
        long[] allDown = {-1}, allUp = {-1};
        for (long t = 30_000; t <= 120_000; t += 100) {
            long tt = t;
            c.at(t, () -> {
                long cross = crossSuspicions(c);
                if (allDown[0] < 0 && cross == 30) allDown[0] = tt;
                if (tt > 90_000 && allUp[0] < 0 && totalSuspicions(c) == 0) allUp[0] = tt;
            });
        }
        c.runUntil(60_000);
        long at60 = crossSuspicions(c);
        c.runUntil(120_000);
        System.out.println("  t=30,0 s  a rede se divide");
        System.out.printf("  t=%4.1f s  todos os 30 pares (5×3 + 3×5) já se veem como DOWN; em t=60 s eram %d de 30%n", allDown[0] / 1000.0, at60);
        System.out.println("  t=90,0 s  a rede volta");
        System.out.printf("  t=%4.1f s  ninguém suspeita de ninguém: o primeiro gossip que atravessa traz heartbeats novos%n", allUp[0] / 1000.0);
        System.out.println("  » Do lado {1..5}, os nós 6, 7 e 8 \"morreram\"; do lado {6..8}, morreram 1 a 5. As duas visões são coerentes e opostas.");
        System.out.println("  » Gossip só informa. Decidir quem pode continuar escrevendo é papel de quórum ou consenso (exemplos 10 e 11).");
    }

    // ---------- helpers ----------

    static List<Long> detectionDelays(GossipCluster c, int target, long crashAt) {
        Map<Integer, Long> first = new TreeMap<>();
        for (GossipCluster.Suspicion s : c.suspicions) {
            if (s.target() == target && s.at() >= crashAt) first.putIfAbsent(s.observer(), s.at() - crashAt);
        }
        List<Long> d = new ArrayList<>(first.values());
        Collections.sort(d);
        return d;
    }

    static long crossSuspicions(GossipCluster c) {
        long count = 0;
        for (GossipNode n : c.nodes.values()) {
            for (Map.Entry<Integer, GossipNode.Member> e : n.members.entrySet()) {
                boolean otherSide = (n.id <= 5) != (e.getKey() <= 5);
                if (otherSide && e.getValue().suspected) count++;
            }
        }
        return count;
    }

    static long totalSuspicions(GossipCluster c) {
        return c.nodes.values().stream().flatMap(n -> n.members.values().stream()).filter(m -> m.suspected).count();
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
