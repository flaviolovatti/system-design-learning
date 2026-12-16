package systemdesign.partitioning.chainreplication;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Demo de chain replication e CRAQ: caminho de escrita e leitura, latência por comprimento da cadeia,
 * vazão de leitura, o que cada jeito de ler devolve e falhas de head, meio e tail.
 * Acompanhe a saída junto com docs/partitioning/84-chain-replication.html.
 */
public class ChainReplicationDemo {

    static final long MS = 1000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_path();
        double[][][] lat = scenario2_latency();
        scenario3_throughput();
        scenario4_readModes();
        scenario5_failures();
        scenario6_tailFailureReads();
        scenario7_compare(lat);
    }

    // ------------------------------------------------------------------ 1
    static void scenario1_path() {
        title("Cenário 1: uma escrita e três leituras numa cadeia n1 → n2 → n3 (1 ms por salto)");
        Chain c = new Chain(new Chain.Options(1 * MS, 100 * MS, 50 * MS, true, true, 100 * MS), "n1", "n2", "n3");
        c.trace(System.out::println);
        c.write(0, "x", 1);
        c.read(MS / 2, "x", Chain.ReadMode.CRAQ, 0, null);   // n1 ainda sujo
        c.read(4 * MS, "x", Chain.ReadMode.TAIL, 0, null);   // tail já confirmou
        c.read(6 * MS, "x", Chain.ReadMode.CRAQ, 0, null);   // n1 já recebeu o ack
        c.run();
        Chain.Report r = c.report();
        System.out.println();
        System.out.printf("escrita confirmada em %s = (3 nós + 1) saltos; consultas de versão ao tail: %d%n",
                Chain.fmtMs(r.p50Us()), c.versionQueries);
        System.out.println("histórico de cada nó é prefixo do anterior: " + (r.prefixOk() ? "sim" : "NÃO"));
    }

    // ------------------------------------------------------------------ 2
    static final int LAT_SAMPLES = 200_000;

    static double[][][] scenario2_latency() {
        title("Cenário 2: latência de escrita × comprimento da cadeia (200 mil escritas sorteadas)");
        System.out.println("salto = 0,5 ms + exponencial de média 0,2 ms + 1% de chance de soluço de 10 ms");
        System.out.println();
        System.out.println("nós   saltos   p50 (ms)   p99 (ms)   p99,9 (ms)");
        for (int n = 1; n <= 7; n++) {
            int nn = n;
            double[] p = Latency.percentiles(r -> Latency.chain(r, nn), LAT_SAMPLES, 84);
            System.out.printf("%3d   %6d   %8.2f   %8.2f   %10.2f%n", n, n + 1, p[0], p[1], p[2]);
        }
        System.out.println();
        System.out.println("tolerar f falhas    desenho                     nós   p50 (ms)   p99 (ms)   p99,9 (ms)");
        double[][][] out = new double[4][3][];
        for (int f = 1; f <= 3; f++) {
            int ff = f;
            out[f][0] = Latency.percentiles(r -> Latency.chain(r, ff + 1), LAT_SAMPLES, 84);
            out[f][1] = Latency.percentiles(r -> Latency.primaryBackup(r, ff + 1), LAT_SAMPLES, 84);
            out[f][2] = Latency.percentiles(r -> Latency.quorum(r, ff), LAT_SAMPLES, 84);
            String[] names = {"cadeia", "primário-backup (todos)", "quórum majoritário"};
            int[] nodes = {f + 1, f + 1, 2 * f + 1};
            for (int d = 0; d < 3; d++)
                System.out.printf("f = %d               %-26s %4d   %8.2f   %8.2f   %10.2f%n", f, names[d], nodes[d],
                        out[f][d][0], out[f][d][1], out[f][d][2]);
        }
        return out;
    }

    // ------------------------------------------------------------------ 3
    static final double CAP = 100_000; // unidades de trabalho por segundo por nó (premissa)
    static final double HOP = 0.5;     // ms por salto nos cenários 3 e 4

    /** Ponto fixo: vazão máxima em que o nó mais carregado (o tail) chega a CAP. */
    static double[] craqCapacity(int n, double w, int keys) {
        double r = 1 - w, lambda = CAP * n, d = 0;
        for (int it = 0; it < 12; it++) {
            Workload wl = new Workload(n, HOP, lambda, w, keys, 200_000, 840 + it);
            d = wl.dirtyFraction();
            double tailLoad = w + r / n + r * (n - 1.0) / n * d;
            lambda = (lambda + CAP / tailLoad) / 2;
        }
        return new double[] {lambda, d};
    }

    static void scenario3_throughput() {
        title("Cenário 3: vazão máxima de leitura+escrita, cada nó faz 100 mil operações/s");
        System.out.println("escrita custa 1 em cada nó; leitura custa 1 no nó que responde; consulta de versão custa 1 no tail");
        System.out.println();
        System.out.println("carga                 nós  escritas   CR (tail)   CRAQ        sujas   teto sem consulta");
        for (int keys : new int[] {10_000, 1}) {
            for (int n : new int[] {3, 5, 7}) {
                for (double w : new double[] {0, 0.05, 0.20, 0.50}) {
                    double cr = CAP / ((1 - w) + w);
                    double[] cq = craqCapacity(n, w, keys);
                    double ceiling = CAP / (w + (1 - w) / n);
                    System.out.printf("%-20s %4d  %7.0f%%   %9s   %9s   %6.2f%%   %9s%n",
                            keys == 1 ? "1 chave quente" : "10.000 chaves", n, w * 100, kops(cr), kops(cq[0]),
                            cq[1] * 100, kops(ceiling));
                }
            }
        }
    }

    static String kops(double x) {
        return String.format("%.0f mil/s", x / 1000);
    }

    // ------------------------------------------------------------------ 4
    static void scenario4_readModes() {
        title("Cenário 4: o que cada jeito de ler devolve (3 nós, 20 mil op/s, 20% escritas, 10 chaves)");
        Workload wl = new Workload(3, HOP, 20_000, 0.20, 10, 200_000, 84);
        System.out.println("modo                                 leituras   no tail   consultas   não confirmada   desatualizada   volta no tempo");
        String[] names = {"só no tail (chain replication)", "CRAQ (limpo local, sujo consulta)", "qualquer nó, última versão aplicada",
                "qualquer nó, última versão limpa"};
        Workload.Read[] modes = {Workload.Read.TAIL, Workload.Read.CRAQ, Workload.Read.LATEST, Workload.Read.CLEAN};
        for (int i = 0; i < modes.length; i++) {
            Workload.ReadStats s = wl.reads(modes[i]);
            System.out.printf("%-36s %8d   %6.1f%%   %9d   %14d   %13d   %14d%n", names[i], s.reads(),
                    100.0 * s.readsAtTail() / s.reads(), s.tailQueries(), s.uncommitted(), s.stale(), s.backInTime());
        }
    }

    // ------------------------------------------------------------------ 5
    record Case(String name, String crash, boolean resend, boolean dedup) {
    }

    static Chain failureRun(Case k) {
        Chain c = new Chain(new Chain.Options(1 * MS, 100 * MS, 30 * MS, k.resend, k.dedup, 1000 * MS),
                "n1", "n2", "n3", "n4");
        for (int i = 0; i < 200; i++) c.write(i * 2 * MS, "k" + (i % 50), i + 1);
        if (k.crash != null) c.crash(101 * MS, k.crash);
        c.run();
        return c;
    }

    static void scenario5_failures() {
        title("Cenário 5: falhas numa cadeia n1 → n2 → n3 → n4 (200 escritas, uma a cada 2 ms)");
        System.out.println("salto 1 ms; o mestre percebe a queda em 100 ms; o cliente reenvia após 30 ms sem resposta");
        System.out.println();
        List<Case> cases = new ArrayList<>(List.of(
                new Case("sem falha", null, true, true),
                new Case("head (n1) cai", "n1", true, true),
                new Case("meio (n2) cai, reenvio do sent list", "n2", true, true),
                new Case("meio (n2) cai, sem reenvio", "n2", false, true),
                new Case("meio (n2) cai, reenvio, sem dedup", "n2", true, false),
                new Case("tail (n4) cai", "n4", true, true)));
        System.out.println("caso                                  confirmadas  nunca  perdidas  duplicadas  reenvios  sent list  p50 (ms)  máx (ms)  head≠tail  réplicas");
        for (Case k : cases) {
            Chain c = failureRun(k);
            Chain.Report r = c.report();
            System.out.printf("%-37s %11d  %5d  %8d  %10d  %8d  %9d  %8.1f  %8.1f  %9d  %s%n", k.name, r.acked(), r.neverAcked(),
                    r.ackedMissingAtTail(), r.duplicatesAtTail(), r.retries(), r.resent(), r.p50Us() / 1000.0,
                    r.maxUs() / 1000.0, r.headThinksCommittedTailLacks(), r.replicasEqual() ? "iguais" : "DIVERGEM");
        }
        System.out.println();
        System.out.println("perdidas = confirmadas ao cliente que não estão no tail final; head≠tail = escritas que o head");
        System.out.println("considera confirmadas (recebeu ack) e o tail não tem; reenvios = tentativas repetidas do cliente");
    }

    // ------------------------------------------------------------------ 6
    static void scenario6_tailFailureReads() {
        title("Cenário 6: leituras enquanto o tail (n4) está fora (uma leitura por ms, 400 ms)");
        System.out.println("modo                         leituras   respondidas   falharam   consultas ao tail");
        for (Chain.ReadMode mode : Chain.ReadMode.values()) {
            for (boolean crash : new boolean[] {false, true}) {
                Chain c = new Chain(new Chain.Options(1 * MS, 100 * MS, 30 * MS, true, true, 1000 * MS),
                        "n1", "n2", "n3", "n4");
                for (int i = 0; i < 200; i++) c.write(i * 2 * MS, "k" + (i % 50), i + 1);
                for (int i = 0; i < 400; i++) c.read(i * MS, "k" + ((i * 7) % 50), mode, i, null);
                if (crash) c.crash(101 * MS, "n4");
                c.run();
                System.out.printf("%-28s %8d   %11d   %8d   %17d%n",
                        (mode == Chain.ReadMode.TAIL ? "só no tail" : "CRAQ") + (crash ? ", tail cai" : ", sem falha"),
                        c.readsIssued, c.readsOk, c.readsIssued - c.readsOk, c.versionQueries);
            }
        }
    }

    // ------------------------------------------------------------------ 7
    static void scenario7_compare(double[][][] lat) {
        title("Cenário 7: para tolerar f falhas (latência do cenário 2)");
        System.out.println("f   desenho                     nós   p50 (ms)   p99 (ms)   quem responde leituras fortes");
        String[] names = {"cadeia (CR/CRAQ)", "primário-backup (todos)", "quórum (Raft/Paxos)"};
        String[] reads = {"tail (CR) ou todos (CRAQ, sujo consulta o tail)", "primário", "líder (com lease) ou quórum de leitura"};
        for (int f = 1; f <= 2; f++) {
            int[] nodes = {f + 1, f + 1, 2 * f + 1};
            for (int d = 0; d < 3; d++)
                System.out.printf("%d   %-26s %4d   %8.2f   %8.2f   %s%n", f, names[d], nodes[d], lat[f][d][0], lat[f][d][1], reads[d]);
        }
        System.out.println();
        System.out.println("cadeia e primário-backup toleram f falhas com f + 1 nós porque não decidem sozinhos quem está");
        System.out.println("vivo: um mestre externo (ele mesmo um grupo Raft/Paxos de 2f + 1 nós) reconfigura a cadeia.");
    }
}
