package systemdesign.casestudies.kvstore;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * Demo do key-value store estilo Dynamo em 8 cenários: as peças dos exemplos 04, 10, 19, 24, 26 e 28
 * trabalhando juntas num sistema só. Acompanhe com docs/casestudies/61-dynamo-kv-store.html.
 */
public class KvStoreDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_ring();
        scenario2_availability();
        scenario3_staleReads();
        scenario4_conflicts();
        scenario5_hintedHandoff();
        scenario6_repair();
        scenario7_membership();
        scenario8_latency();
    }

    /** Anel com vnodes: quem guarda cada chave e quanto se move quando um nó entra. */
    static void scenario1_ring() {
        title("Cenário 1 — O anel: 8 nós × 64 vnodes, N = 3, 100 mil chaves");
        Cluster c = new Cluster(8, 64, 1);
        System.out.println("  lista de preferência de \"carrinho:ana\": " + c.owners("carrinho:ana") + "  (o 1º coordena; os 3 guardam)");
        int keys = 100_000;
        Map<String, Integer> replicas = new HashMap<>();
        List<List<String>> before = new ArrayList<>();
        for (int i = 0; i < keys; i++) {
            List<String> o = new ArrayList<>(c.owners("k" + i));
            before.add(o);
            for (String n : o) replicas.merge(n, 1, Integer::sum);
        }
        double avg = 3.0 * keys / 8;
        int max = replicas.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        int min = replicas.values().stream().mapToInt(Integer::intValue).min().orElse(0);
        System.out.printf("  réplicas por nó: mín %s · máx %s · média %s (máx ÷ média = %.2f)%n", fmt(min), fmt(max), fmt((long) avg), max / avg);
        c.addNode("n9");
        int changed = 0, copies = 0;
        for (int i = 0; i < keys; i++) {
            List<String> now = c.owners("k" + i);
            if (!now.equals(before.get(i))) changed++;
            for (String n : now) if (!before.get(i).contains(n)) copies++;
        }
        System.out.printf("  n9 entra: %s chaves (%.1f%%) mudam algum dono; %s réplicas copiadas para n9 (%.1f%% das 300 mil)%n",
                fmt(changed), 100.0 * changed / keys, fmt(copies), 100.0 * copies / (3.0 * keys));
        System.out.println("  » Cada chave mora em 3 nós consecutivos do anel. Um nó novo pega ~1/9 das réplicas, tirando um pouco de cada vizinho (exemplo 04).");
    }

    /** N, R, W e o sloppy quorum: quantas escritas e leituras dão certo com nós fora do ar. */
    static void scenario2_availability() {
        title("Cenário 2 — Disponibilidade: N = 3, 8 nós, 2.000 chaves, k nós fora do ar");
        int[][] rw = {{1, 1}, {2, 2}, {1, 3}, {3, 1}};
        System.out.printf("  %-14s %-9s %16s %16s %16s%n", "R, W", "quórum", "0 fora (esc/leit)", "1 fora", "2 fora");
        for (int[] x : rw) {
            for (boolean sloppy : new boolean[]{false, true}) {
                StringBuilder row = new StringBuilder(String.format("  R=%d, W=%d      %-9s", x[0], x[1], sloppy ? "sloppy" : "estrito"));
                for (int down = 0; down <= 2; down++) {
                    Cluster c = new Cluster(8, 64, 2);
                    c.r = x[0]; c.w = x[1]; c.sloppy = sloppy;
                    for (int d = 1; d <= down; d++) c.nodes.get("n" + (d * 3)).up = false;   // n3, n6
                    int wOk = 0, rOk = 0;
                    for (int i = 0; i < 2000; i++) {
                        String key = "k" + i;
                        String coord = firstUp(c);
                        if (c.put(coord, key, "v", new VClock()).ok()) wOk++;
                        if (c.get(coord, key).ok()) rOk++;
                    }
                    row.append(String.format(" %7.1f%% / %5.1f%%", wOk / 20.0, rOk / 20.0));
                }
                System.out.println(row);
            }
        }
        System.out.println("  » Estrito: a escrita precisa de W dos 3 DONOS. Com W = 3, qualquer dono fora derruba as escritas das chaves dele.");
        System.out.println("  » Sloppy: o próximo nó saudável do anel aceita no lugar do dono, e as escritas não falham enquanto houver N nós vivos.");
    }

    /** R + W > N: leituras velhas logo depois da escrita (o modelo do exemplo 10). */
    static void scenario3_staleReads() {
        title("Cenário 3 — Leitura logo depois da escrita: % de leituras velhas (N = 3, 100 mil tentativas)");
        int[][] rw = {{1, 1}, {1, 2}, {2, 1}, {2, 2}, {1, 3}, {3, 1}};
        double[] delays = {0, 1, 5, 20};
        System.out.printf("  %-10s %8s", "R, W", "R+W>N");
        for (double d : delays) System.out.printf(" %10s", "+" + (int) d + " ms");
        System.out.println();
        Random rnd = new Random(3);
        for (int[] x : rw) {
            System.out.printf("  R=%d, W=%d %8s", x[0], x[1], x[0] + x[1] > 3 ? "sim" : "não");
            for (double d : delays) {
                int stale = 0, trials = 100_000;
                for (int t = 0; t < trials; t++) {
                    double[] arrive = new double[3];      // quando a escrita chega a cada réplica
                    double[] acks = new double[3];
                    for (int j = 0; j < 3; j++) { double l = lat(rnd); arrive[j] = l / 2; acks[j] = l; }
                    double[] sorted = acks.clone(); Arrays.sort(sorted);
                    double readStart = sorted[x[1] - 1] + d;
                    Integer[] order = {0, 1, 2};
                    double[] reqArrive = new double[3], respAt = new double[3];
                    for (int j = 0; j < 3; j++) { double l = lat(rnd); reqArrive[j] = readStart + l / 2; respAt[j] = readStart + l; }
                    Arrays.sort(order, (a, b) -> Double.compare(respAt[a], respAt[b]));
                    boolean fresh = false;
                    for (int k = 0; k < x[0]; k++) if (arrive[order[k]] <= reqArrive[order[k]]) fresh = true;
                    if (!fresh) stale++;
                }
                System.out.printf(" %9.2f%%", 100.0 * stale / trials);
            }
            System.out.println();
        }
        System.out.println("  » Com R + W > N, as R réplicas lidas sempre incluem uma que já confirmou a escrita: 0% de leitura velha.");
        System.out.println("  » Com R + W ≤ N, a leitura pode cair só em réplicas que ainda não receberam. Esperar alguns ms resolve quase tudo.");
    }

    /** Partição: dois lados escrevem no mesmo carrinho. Vector clocks guardam os dois; LWW perde um. */
    static void scenario4_conflicts() {
        title("Cenário 4 — Partição: os dois lados mexem no mesmo carrinho (1.000 carrinhos, R = W = 2)");
        Cluster c = new Cluster(8, 64, 4);
        int carts = 1000;
        for (int i = 0; i < carts; i++) c.put("n1", "carrinho:" + i, "livro", new VClock());
        c.sideA = new HashSet<>(List.of("n1", "n2", "n3", "n4"));
        Random rnd = new Random(4);
        for (int i = 0; i < carts; i++) {
            String key = "carrinho:" + i;
            c.now = 1000 + rnd.nextInt(100);
            addItem(c, "n1", key, "caneca");                 // lado A
            c.now = 1000 + rnd.nextInt(100);
            addItem(c, "n5", key, "fone");                   // lado B
        }
        Map<Integer, Integer> example = new HashMap<>();
        c.sideA = null;
        int delivered = c.deliverHints();
        int twoSiblings = 0, lwwLost = 0, vcLost = 0, oneRead = 0;
        String shown = null;
        for (int i = 0; i < carts; i++) {
            String key = "carrinho:" + i;
            Cluster.Read rd = c.get("n1", key);
            if (rd.siblings().size() >= 2) twoSiblings++;
            if (shown == null && rd.siblings().size() >= 2) shown = describe(rd.siblings());
            Versioned lww = rd.siblings().stream().max((a, b) -> Long.compare(a.wallClockMs(), b.wallClockMs())).orElseThrow();
            if (items(lww.value()).size() < 3) lwwLost += 3 - items(lww.value()).size();
            Set<String> union = new TreeSet<>();
            for (Versioned v : rd.siblings()) union.addAll(items(v.value()));
            vcLost += 3 - union.size();
            VClock ctx = VClock.merge(rd.siblings().stream().map(Versioned::full).toList());
            c.put("n1", key, String.join(",", union), ctx);
            if (c.get("n1", key).siblings().size() == 1) oneRead++;
        }
        System.out.printf("  depois da partição: %s hints entregues · %s de %s carrinhos voltam com 2 irmãs%n", fmt(delivered), fmt(twoSiblings), fmt(carts));
        System.out.println("  exemplo: " + shown);
        System.out.printf("  last-write-wins (fica a de maior horário): %s itens perdidos%n", fmt(lwwLost));
        System.out.printf("  vector clock + união pelo cliente: %d itens perdidos · %s de %s carrinhos voltam a 1 versão depois de gravar o merge%n", vcLost, fmt(oneRead), fmt(carts));
        // remoção que ressuscita
        Cluster d = new Cluster(8, 64, 5);
        d.put("n1", "carrinho:bia", "livro,caneca", new VClock());
        d.sideA = new HashSet<>(List.of("n1", "n2", "n3", "n4"));
        Cluster.Read a = d.get("n1", "carrinho:bia");
        d.put("n1", "carrinho:bia", "caneca", VClock.merge(a.siblings().stream().map(Versioned::full).toList()));   // tira o livro
        addItem(d, "n5", "carrinho:bia", "fone");
        d.sideA = null; d.deliverHints();
        Set<String> u = new TreeSet<>();
        for (Versioned v : d.get("n1", "carrinho:bia").siblings()) u.addAll(items(v.value()));
        System.out.println("  remover o livro de um lado e pôr o fone do outro → união = " + u + "  (o livro removido voltou)");
        System.out.println("  » O relógio não decide: guarda as duas versões e o cliente junta. A união não perde itens, mas ressuscita remoções;");
        System.out.println("    o OR-Set do exemplo 26 resolve isso guardando quem adicionou cada item.");
    }

    /** Um nó fora por 60 s: com sloppy quorum, os vizinhos guardam hints e devolvem quando ele volta. */
    static void scenario5_hintedHandoff() {
        title("Cenário 5 — n3 fora do ar durante 10 mil escritas (N = 3, W = 2)");
        System.out.printf("  %-26s %12s %10s %20s %20s%n", "", "escritas ok", "hints", "n3 sem a chave (volta)", "depois do handoff");
        for (boolean sloppy : new boolean[]{false, true}) {
            Cluster c = new Cluster(8, 64, 6);
            c.sloppy = sloppy; c.w = 2;
            c.nodes.get("n3").up = false;
            int ok = 0, n3keys = 0;
            for (int i = 0; i < 10_000; i++) {
                String key = "h" + i;
                if (c.put("n1", key, "v" + i, new VClock()).ok()) ok++;
                if (c.owners(key).contains("n3")) n3keys++;
            }
            int hints = c.nodes.values().stream().mapToInt(Node::hintCount).sum();
            c.nodes.get("n3").up = true;
            int missingBefore = missingOn(c, "n3", 10_000, "h");
            c.deliverHints();
            int missingAfter = missingOn(c, "n3", 10_000, "h");
            System.out.printf("  %-26s %12s %10s %20s %20s%n", sloppy ? "sloppy quorum + hints" : "quórum estrito", fmt(ok), fmt(hints),
                    fmt(missingBefore) + " de " + fmt(n3keys), fmt(missingAfter));
        }
        System.out.println("  » Com W = 2 os dois modos aceitam todas as escritas: 2 dos 3 donos estão vivos.");
        System.out.println("  » Sem hints, n3 volta sem as escritas do período e fica assim até alguém reparar (cenário 6).");
    }

    /** Read repair conserta só o que é lido; anti-entropy com Merkle tree conserta o resto. */
    static void scenario6_repair() {
        title("Cenário 6 — Reparo: n3 voltou sem as escritas do período (quórum estrito, como no cenário 5)");
        Cluster c = new Cluster(8, 64, 6);
        c.sloppy = false;
        c.nodes.get("n3").up = false;
        for (int i = 0; i < 10_000; i++) c.put("n1", "h" + i, "v" + i, new VClock());
        c.nodes.get("n3").up = true;
        int start = missingOn(c, "n3", 10_000, "h");
        Random rnd = new Random(7);
        System.out.printf("  %-34s %22s%n", "", "n3 ainda sem a chave");
        System.out.printf("  %-34s %22s%n", "antes", fmt(start));
        c.readRepair = true; c.r = 2;
        int reads = 0;
        for (int target : new int[]{10_000, 50_000}) {
            while (reads < target) {
                c.get(pickUp(c, rnd), "h" + zipf(rnd, 10_000));
                reads++;
            }
            System.out.printf("  %-34s %22s%n", "depois de " + fmt(target) + " leituras (Zipf)", fmt(missingOn(c, "n3", 10_000, "h")));
        }
        int compared = 0, differing = 0, sent = 0, fixed = 0, naive = 0;
        for (Node other : c.nodes.values()) {
            if (other.id.equals("n3")) continue;
            List<String> shared = new ArrayList<>();
            for (int i = 0; i < 10_000; i++) {
                List<String> o = c.owners("h" + i);
                if (o.contains("n3") && o.contains(other.id)) shared.add("h" + i);
            }
            if (shared.isEmpty()) continue;
            Merkle.Result m = Merkle.sync(c.nodes.get("n3"), other, shared);
            compared += m.hashesCompared(); differing += m.bucketsDiffering(); sent += m.keysSent(); fixed += m.keysFixed();
            naive += 2 * shared.size();
        }
        System.out.printf("  %-34s %22s%n", "depois da anti-entropy (Merkle)", fmt(missingOn(c, "n3", 10_000, "h")));
        System.out.printf("  anti-entropy com os vizinhos: %s hashes comparados, %s buckets diferentes, %s chaves trocadas (comparar tudo trocaria %s)%n",
                fmt(compared), fmt(differing), fmt(sent), fmt(naive));
        System.out.println("  » Read repair é de graça, mas só conserta o que alguém lê: a cauda fria fica errada para sempre.");
        System.out.println("  » A anti-entropy varre tudo em segundo plano e só troca os buckets que diferem (exemplo 24).");
    }

    /** Membership por gossip: quanto tempo até todos saberem de uma queda ou de um nó novo. */
    static void scenario7_membership() {
        title("Cenário 7 — Membership por gossip (1 troca por segundo, timeout de 5 s, 20 execuções)");
        System.out.printf("  %-8s %26s %26s %20s%n", "nós", "1º a perceber a queda (s)", "todos perceberam (s)", "todos conhecem o novo (s)");
        for (int n : new int[]{8, 32, 128}) {
            double first = 0, all = 0, join = 0;
            for (int s = 0; s < 20; s++) {
                Gossip.Result r = Gossip.detectCrash(n, 5, 100 + s);
                first += r.secondsUntilFirstKnows(); all += r.secondsUntilAllKnow();
                join += Gossip.join(n, 200 + s);
            }
            System.out.printf("  %-8d %26.1f %26.1f %20.1f%n", n, first / 20, all / 20, join / 20);
        }
        System.out.println("  » Ninguém avisa a queda: cada nó percebe sozinho quando o heartbeat para de subir (exemplo 19).");
        System.out.println("  » Enquanto isso, o coordenador ainda manda para o nó morto; o sloppy quorum cobre esse intervalo.");
    }

    /** R e W escolhem a latência: a resposta sai na R-ésima (ou W-ésima) mais rápida. */
    static void scenario8_latency() {
        title("Cenário 8 — Latência com N = 3 (20 mil operações; 2% das respostas lentas)");
        System.out.printf("  %-8s %18s %18s %26s%n", "R ou W", "p50", "p99", "p99 com um nó de disco lento");
        for (int k = 1; k <= 3; k++) {
            double[] normal = latencies(k, null), slow = latencies(k, "n2");
            System.out.printf("  %-8d %15.2f ms %15.2f ms %23.2f ms%n", k, pct(normal, 50), pct(normal, 99), pct(slow, 99));
        }
        System.out.println("  » Esperar 1 das 3 réplicas foge da cauda; esperar as 3 herda a pior. Por isso Dynamo usa R e W menores que N.");
    }

    // ---------- helpers ----------

    static void addItem(Cluster c, String coord, String key, String item) {
        Cluster.Read rd = c.get(coord, key);
        Set<String> s = new TreeSet<>();
        for (Versioned v : rd.siblings()) s.addAll(items(v.value()));
        s.add(item);
        VClock ctx = VClock.merge(rd.siblings().stream().map(Versioned::full).toList());
        c.put(coord, key, String.join(",", s), ctx);
    }

    static Set<String> items(String v) {
        return v.isEmpty() ? new TreeSet<>() : new TreeSet<>(List.of(v.split(",")));
    }

    static String describe(List<Versioned> vs) {
        StringBuilder sb = new StringBuilder();
        for (Versioned v : vs) sb.append("[").append(v.value()).append(" ").append(v.full()).append("] ");
        return sb.toString().trim();
    }

    static int missingOn(Cluster c, String node, int keys, String prefix) {
        int missing = 0;
        for (int i = 0; i < keys; i++) {
            String k = prefix + i;
            if (c.owners(k).contains(node) && c.nodes.get(node).read(k).isEmpty()) missing++;
        }
        return missing;
    }

    static String firstUp(Cluster c) {
        for (Node n : c.nodes.values()) if (n.up) return n.id;
        throw new IllegalStateException();
    }

    static String pickUp(Cluster c, Random rnd) {
        List<String> up = c.nodes.values().stream().filter(n -> n.up).map(n -> n.id).toList();
        return up.get(rnd.nextInt(up.size()));
    }

    static int zipf(Random rnd, int n) {
        double x = rnd.nextDouble();
        return (int) Math.min(n - 1, Math.floor(Math.pow(n, x)) - 1);
    }

    static double lat(Random rnd) {
        double l = 1 + -Math.log(1 - rnd.nextDouble());
        if (rnd.nextDouble() < 0.02) l += 20 + 40 * rnd.nextDouble();
        return l;
    }

    static double[] latencies(int k, String slow) {
        Cluster c = new Cluster(8, 64, 8);
        c.r = k; c.w = k; c.slowNode = slow; c.readRepair = false;
        double[] out = new double[20_000];
        for (int i = 0; i < out.length; i++) out[i] = c.get("n1", "k" + (i % 500)).latencyMs();
        return out;
    }

    static double pct(double[] xs, double p) {
        double[] s = xs.clone();
        Arrays.sort(s);
        return s[(int) Math.min(s.length - 1, Math.ceil(p / 100 * s.length) - 1)];
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
