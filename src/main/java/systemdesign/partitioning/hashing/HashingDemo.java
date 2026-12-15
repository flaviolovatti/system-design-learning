package systemdesign.partitioning.hashing;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Demo de rendezvous hashing, jump hash e maglev, comparados com hash mod N e o anel do exemplo 04.
 * Acompanhe a saída junto com docs/partitioning/71-rendezvous-jump-hash.html.
 */
public class HashingDemo {

    static final int KEYS = 1_000_000;
    static final long[] H = new long[KEYS];

    static {
        for (int i = 0; i < KEYS; i++) H[i] = Hash.of("chave:" + i);
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_balance();
        scenario2_addNode();
        scenario3_removeMiddle();
        scenario4_cost();
        scenario5_weights();
        scenario6_replicas();
        scenario7_whenToUse();
    }

    /** Uma forma de montar cada estratégia para uma lista de nós. */
    record Builder(String name, Function<List<String>, Placement> make) {
    }

    static List<Builder> builders() {
        return List.of(
                new Builder("hash mod N", l -> new Placement.ModN(l.size())),
                new Builder("anel, 1 vnode/nó", l -> new Placement.Ring(l, 1)),
                new Builder("anel, 100 vnodes/nó", l -> new Placement.Ring(l, 100)),
                new Builder("rendezvous (HRW)", Placement.Rendezvous::new),
                new Builder("jump hash", l -> new Placement.Jump(l.size())),
                new Builder("maglev", Placement.Maglev::new));
    }

    static String[] assign(Placement p, List<String> nodes, int keys) {
        String[] out = new String[keys];
        for (int i = 0; i < keys; i++) out[i] = nodes.get(p.node(H[i]));
        return out;
    }

    static double moved(String[] a, String[] b) {
        int m = 0;
        for (int i = 0; i < a.length; i++) if (!a[i].equals(b[i])) m++;
        return 100.0 * m / a.length;
    }

    static double[] balance(Placement p, int n, int keys) {
        long[] c = new long[n];
        for (int i = 0; i < keys; i++) c[p.node(H[i])]++;
        long max = 0, min = Long.MAX_VALUE;
        for (long x : c) { max = Math.max(max, x); min = Math.min(min, x); }
        double mean = (double) keys / n;
        return new double[]{max / mean, min / mean};
    }

    static void scenario1_balance() {
        title("Cenário 1 — Equilíbrio: 1 milhão de chaves em 10 nós (maior e menor nó ÷ média)");
        List<String> nodes = Placement.names(10);
        System.out.printf("  %-24s %10s %10s%n", "estratégia", "maior", "menor");
        List<Builder> bs = new ArrayList<>(builders());
        bs.add(2, new Builder("anel, 10 vnodes/nó", l -> new Placement.Ring(l, 10)));
        bs.add(4, new Builder("anel, 1.000 vnodes/nó", l -> new Placement.Ring(l, 1000)));
        for (Builder b : bs) {
            double[] r = balance(b.make().apply(nodes), 10, KEYS);
            System.out.printf("  %-24s %9.3f× %9.3f×%n", b.name(), r[0], r[1]);
        }
        System.out.println("  » Com chaves aleatórias, mod N, rendezvous e jump ficam a ~0,3% da média: o desvio é só o ruído do sorteio.");
        System.out.println("  » O anel com poucos vnodes desequilibra: o nó dono do maior arco recebe muito mais.");
    }

    static void scenario2_addNode() {
        title("Cenário 2 — Um nó entra no fim: 10 → 11 (ideal: mover 1/11 = 9,09% das chaves)");
        List<String> before = Placement.names(10), after = Placement.names(11);
        System.out.printf("  %-24s %12s%n", "estratégia", "chaves movidas");
        for (Builder b : builders()) {
            double m = moved(assign(b.make().apply(before), before, KEYS), assign(b.make().apply(after), after, KEYS));
            System.out.printf("  %-24s %11.2f%%%n", b.name(), m);
        }
        System.out.println("  » mod N move quase tudo (só fica no lugar a chave cujo resto não muda).");
        System.out.println("  » Rendezvous e jump movem o mínimo: só as chaves que o nó novo passa a ganhar (1/11).");
        System.out.println("  » O anel também só move o que o nó novo ganha, mas quanto ele ganha depende do sorteio dos arcos.");
    }

    static void scenario3_removeMiddle() {
        title("Cenário 3 — Um nó do MEIO sai: 10 nós, n4 cai (ideal: mover 10%, só as chaves do n4)");
        List<String> before = Placement.names(10);
        List<String> after = new ArrayList<>(before);
        after.remove("n4");
        System.out.printf("  %-34s %12s%n", "estratégia", "chaves movidas");
        for (Builder b : builders()) {
            if (b.name().equals("jump hash")) continue;
            double m = moved(assign(b.make().apply(before), before, KEYS), assign(b.make().apply(after), after, KEYS));
            System.out.printf("  %-34s %11.2f%%%n", b.name(), m);
        }
        double jumpRenumber = moved(assign(new Placement.Jump(10), before, KEYS), assign(new Placement.Jump(9), after, KEYS));
        List<String> swapped = new ArrayList<>(before);
        swapped.set(4, "n9");
        swapped.remove(9);
        double jumpSwap = moved(assign(new Placement.Jump(10), before, KEYS), assign(new Placement.Jump(9), swapped, KEYS));
        List<String> lastOut = Placement.names(9);
        double jumpLast = moved(assign(new Placement.Jump(10), before, KEYS), assign(new Placement.Jump(9), lastOut, KEYS));
        System.out.printf("  %-34s %11.2f%%%n", "jump, renumerando n5..n9", jumpRenumber);
        System.out.printf("  %-34s %11.2f%%%n", "jump, n9 assume o número 4", jumpSwap);
        System.out.printf("  %-34s %11.2f%%%n", "jump, se fosse o último (n9) a sair", jumpLast);
        System.out.println("  » Jump só encolhe pelo fim. Tirar um do meio obriga a renumerar (move muito) ou a mover o último");
        System.out.println("    para o buraco (move quase o dobro: as chaves do n4 e 8/9 das do n9). Por isso ele combina com shards numerados, não com servidores.");
        System.out.println("  » Maglev move um pouco mais que o mínimo: a tabela é refeita e alguns compartimentos trocam de dono.");
    }

    /**
     * Custo contado, não cronometrado (tempo varia a cada execução): "passos" por consulta.
     *  mod N = 1 resto · anel = 1 re-hash do texto + comparações na árvore (⌈log2(pontos)⌉)
     *  rendezvous = N hashes (chave, nó) · jump = iterações do laço, contadas nas 200 mil chaves
     *  maglev = 1 leitura de tabela.
     */
    static void scenario4_cost() {
        title("Cenário 4 — Custo por consulta e memória (200 mil consultas; passos contados, não tempo)");
        int q = 200_000;
        System.out.printf("  %-24s %8s %16s %14s%n", "estratégia", "N", "passos/consulta", "memória");
        for (int n : new int[]{10, 100, 1000}) {
            List<String> nodes = Placement.names(n);
            for (Builder b : builders()) {
                if (b.name().equals("anel, 1 vnode/nó")) continue;
                Placement p = b.make().apply(nodes);
                double steps = switch (p.name()) {
                    case "hash mod N" -> 1;
                    case "rendezvous (HRW)" -> n;
                    case "jump hash" -> jumpIterations(n, q);
                    default -> p.name().startsWith("anel") ? 1 + Math.ceil(Math.log(n * 100.0) / Math.log(2))
                            : 1;   // maglev: uma leitura de tabela
                };
                System.out.printf("  %-24s %8d %16.1f %14s%n", b.name(), n, steps, bytes(p.memoryBytes()));
            }
        }
        System.out.println("  (passos: mod N = 1 resto; anel = 1 re-hash + comparações na árvore; rendezvous = N hashes;");
        System.out.println("   jump = iterações do laço, média nas 200 mil chaves; maglev = 1 leitura de tabela)");
        System.out.println("  » Rendezvous custa O(N): bom até dezenas ou centenas de nós, caro com milhares.");
        System.out.println("  » Jump não guarda nada e cresce com log N; maglev é uma leitura de tabela (256 KB por backend set).");
        System.out.println("  » O anel do exemplo 04 recebe texto e re-hasheia: parte do custo dele é isso, não a busca no TreeMap.");
    }

    /** Média de iterações do laço do jump hash (mesmo algoritmo de Placement.Jump), contada exatamente. */
    static double jumpIterations(int numBuckets, int q) {
        long total = 0;
        for (int i = 0; i < q; i++) {
            long key = H[(i * 7) % KEYS], b = -1, j = 0;
            while (j < numBuckets) {
                b = j;
                key = key * 2862933555777941757L + 1;
                j = (long) ((b + 1) * ((double) (1L << 31) / (double) ((key >>> 33) + 1)));
                total++;
            }
        }
        return total / (double) q;
    }

    static void scenario5_weights() {
        title("Cenário 5 — Pesos: nós com capacidade 1, 1, 2 e 4 (ideal: 12,5%, 12,5%, 25%, 50%)");
        List<String> nodes = Placement.names(4);
        double[] w = {1, 1, 2, 4};
        Placement.Rendezvous r = new Placement.Rendezvous(nodes, w);
        long[] c = new long[4];
        for (int i = 0; i < KEYS; i++) c[r.node(H[i])]++;
        System.out.printf("  rendezvous −w/ln(u):     %s%n", shares(c));
        systemdesign.partitioning.consistenthashing.ConsistentHashRing ring =
                new systemdesign.partitioning.consistenthashing.ConsistentHashRing(v -> Hash.of(v) >>> 32, 100);
        for (int i = 0; i < 4; i++) ring.addNode(nodes.get(i), (int) w[i]);
        long[] c2 = new long[4];
        for (int i = 0; i < KEYS; i++) c2[nodes.indexOf(ring.nodeFor(Long.toHexString(H[i])))]++;
        System.out.printf("  anel, 100 vnodes × peso: %s%n", shares(c2));
        List<String> before = nodes;
        double[] w2 = {1, 1, 2, 8};
        Placement.Rendezvous r2 = new Placement.Rendezvous(nodes, w2);
        int moved = 0, toN3 = 0;
        for (int i = 0; i < KEYS; i++) {
            int a = r.node(H[i]), b = r2.node(H[i]);
            if (a != b) { moved++; if (b == 3) toN3++; }
        }
        System.out.printf("  dobrar o peso do n3 (4 → 8): %,.2f%% das chaves mudam, %,.1f%% delas indo para o próprio n3 (ideal: 100%%)%n",
                100.0 * moved / KEYS, 100.0 * toN3 / Math.max(1, moved));
        if (before.isEmpty()) System.out.print("");
        System.out.println("  » Com a nota −w/ln(u), a chance de vencer é proporcional ao peso, e mudar um peso só move chaves de e para aquele nó.");
        System.out.println("  » Jump não tem peso: o truque é dar mais de um número (bucket) a um nó maior.");
    }

    static void scenario6_replicas() {
        title("Cenário 6 — Réplicas: 3 por chave em 10 nós; n4 falha");
        List<String> nodes = Placement.names(10);
        Placement.Rendezvous r = new Placement.Rendezvous(nodes);
        Placement.Ring ring = new Placement.Ring(nodes, 100);
        int keys = 200_000;
        long[] load = new long[10];
        int rChanged = 0, ringChanged = 0, distinctBad = 0;
        List<String> without = new ArrayList<>(nodes);
        without.remove("n4");
        Placement.Rendezvous rAfter = new Placement.Rendezvous(without);
        Placement.Ring ringAfter = new Placement.Ring(without, 100);
        for (int i = 0; i < keys; i++) {
            int[] t = r.top(H[i], 3);
            for (int x : t) load[x]++;
            if (t[0] == t[1] || t[1] == t[2] || t[0] == t[2]) distinctBad++;
            java.util.Set<String> a = new java.util.HashSet<>(), b = new java.util.HashSet<>();
            for (int x : t) a.add(nodes.get(x));
            for (int x : rAfter.top(H[i], 3)) b.add(without.get(x));
            if (!a.equals(b)) rChanged++;
            if (!new java.util.HashSet<>(ring.replicas(H[i], 3)).equals(new java.util.HashSet<>(ringAfter.replicas(H[i], 3)))) ringChanged++;
        }
        long max = 0, min = Long.MAX_VALUE;
        for (long x : load) { max = Math.max(max, x); min = Math.min(min, x); }
        double mean = keys * 3.0 / 10;
        System.out.printf("  rendezvous top-3: réplicas sempre distintas (%d repetições); carga de réplicas %,.3f× a %,.3f× da média%n", distinctBad, min / mean, max / mean);
        System.out.printf("  quando n4 sai, o conjunto de réplicas muda em: rendezvous %.2f%% · anel %.2f%% (ideal: 30%%, as chaves com n4 no conjunto)%n",
                100.0 * rChanged / keys, 100.0 * ringChanged / keys);
        System.out.println("  » Nos dois, só mudam as chaves que tinham o n4 entre as 3; a 4ª maior nota (ou o próximo do anel) assume.");
        System.out.println("  » No anel, o n4 aparecia em menos conjuntos que a média (arcos desiguais), por isso muda menos que 30%.");
    }

    static void scenario7_whenToUse() {
        title("Cenário 7 — Quando usar cada um");
        String[][] rows = {
                {"hash mod N", "N nunca muda (ou mudar é raro e dá para migrar tudo)"},
                {"anel com vnodes", "nós entram e saem em qualquer posição, pesos e réplicas; aceita gastar memória"},
                {"rendezvous", "poucos nós (dezenas), clientes que precisam concordar sem estado compartilhado, réplicas e pesos simples"},
                {"jump hash", "shards numerados que só crescem pelo fim (bancos, partições), zero memória"},
                {"maglev", "balanceador de carga: consulta O(1) por pacote e mudança quase mínima"}};
        for (String[] r : rows) System.out.printf("  %-18s %s%n", r[0], r[1]);
    }

    static String shares(long[] c) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < c.length; i++) sb.append(String.format("n%d %5.2f%%  ", i, 100.0 * c[i] / KEYS));
        return sb.toString().trim();
    }

    static String bytes(long b) {
        if (b == 0) return "0";
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format("%.1f KB", b / 1024.0);
        return String.format("%.1f MB", b / 1048576.0);
    }
}
