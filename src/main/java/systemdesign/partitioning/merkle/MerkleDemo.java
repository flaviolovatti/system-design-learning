package systemdesign.partitioning.merkle;

import static systemdesign.common.Console.title;

import java.util.Locale;
import java.util.Random;

/**
 * Demo de árvores de Merkle e anti-entropy em 6 cenários.
 * Acompanhe a saída junto com docs/partitioning/24-merkle-anti-entropy.html.
 */
public class MerkleDemo {

    static final int N = 100_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_inSync();
        scenario2_lostWrites();
        scenario3_howManyDifferences();
        scenario4_treeShape();
        scenario5_buildCost();
        scenario6_conflicts();
    }

    /** Réplicas iguais: uma comparação de raiz basta. */
    static void scenario1_inSync() {
        title("Cenário 1 — Réplicas em sincronia: 100 mil chaves, árvore binária de profundidade 15 (32.768 folhas)");
        Replica a = load("A", N), b = load("B", N);
        MerkleTree ta = MerkleTree.build(a, 2, 15);
        MerkleTree tb = MerkleTree.build(b, 2, 15);
        AntiEntropy.Diff d = AntiEntropy.diff(ta, tb);
        System.out.printf("  raiz de A: %s…   raiz de B: %s…%n", MerkleTree.hex(ta.root(), 8), MerkleTree.hex(tb.root(), 8));
        System.out.printf("  comparação: %d hash, %d ida e volta, %d bytes → em sincronia, nada a fazer%n", d.hashesCompared(), d.roundTrips(), d.treeBytes());
        System.out.printf("  alternativa ingênua (mandar chave + hash de cada valor): %s%n", size(AntiEntropy.naiveBytes(a)));
        System.out.printf("  construir a árvore de A: %s hasheados (~%,.0f ms a %d MB/s de SHA-256) · árvore ocupa %s na memória%n",
                size(ta.bytesHashed), estMs(ta.bytesHashed), HASH_MB_PER_S, size(ta.memoryBytes()));
        System.out.println("  » A raiz resume a réplica inteira. Raízes iguais = dados iguais (a menos de colisão de SHA-256).");
    }

    /** A réplica B perdeu 10 escritas (estava fora e o hinted handoff não chegou). */
    static void scenario2_lostWrites() {
        title("Cenário 2 — B perdeu 10 escritas: 7 atualizações e 3 chaves novas que só A tem");
        Replica a = load("A", N), b = load("B", N);
        Random rnd = new Random(2);
        for (int i = 0; i < 7; i++) a.write(key(rnd.nextInt(N)), "perfil atualizado " + i, 2_000_000 + i);
        for (int i = 0; i < 3; i++) a.write(key(N + i), "perfil novo " + i, 2_000_100 + i);
        int truth = AntiEntropy.trueDifferences(a, b);
        MerkleTree ta = MerkleTree.build(a, 2, 15), tb = MerkleTree.build(b, 2, 15);
        AntiEntropy.Diff d = AntiEntropy.diff(ta, tb);
        System.out.printf("  raízes: A %s… × B %s… → diferentes, descer%n", MerkleTree.hex(ta.root(), 8), MerkleTree.hex(tb.root(), 8));
        System.out.printf("  diff: %d hashes comparados em %d idas e voltas (%s) → %d buckets diferentes (de 32.768)%n",
                d.hashesCompared(), d.roundTrips(), size(d.treeBytes()), d.buckets().size());
        AntiEntropy.Repair r = AntiEntropy.repair(a, b, ta, d.buckets());
        System.out.printf("  reparo: %d entradas trocadas (%s) para corrigir %d chaves (%d diferenças reais) · %d de A para B, %d de B para A%n",
                r.keysStreamed(), size(r.bytesStreamed()), r.keysFixed(), truth, r.toB(), r.toA());
        MerkleTree ta2 = MerkleTree.build(a, 2, 15), tb2 = MerkleTree.build(b, 2, 15);
        System.out.printf("  depois: raízes %s · diferenças reais: %d%n", java.util.Arrays.equals(ta2.root(), tb2.root()) ? "IGUAIS" : "diferentes", AntiEntropy.trueDifferences(a, b));
        System.out.printf("  total trafegado: %s, contra %s para mandar chave + hash de tudo%n", size(d.treeBytes() + r.bytesStreamed()), size(AntiEntropy.naiveBytes(a)));
        System.out.println("  » Só os ramos com hashes diferentes foram percorridos. Cada bucket diferente veio inteiro: ~3 chaves por bucket.");
    }

    /** Quanto mais diferenças, mais da árvore é percorrida, até ela deixar de compensar. */
    static void scenario3_howManyDifferences() {
        title("Cenário 3 — Custo em função do número de chaves diferentes (100 mil chaves, profundidade 15)");
        System.out.printf("  %10s %12s %14s %16s %14s %16s%n", "diferentes", "hashes", "bytes da árvore", "entradas no reparo", "total Merkle", "total ingênuo");
        for (int diffs : new int[]{1, 10, 100, 1_000, 10_000, 50_000}) {
            Replica a = load("A", N), b = load("B", N);
            Random rnd = new Random(diffs);
            java.util.Set<Integer> chosen = new java.util.HashSet<>();
            while (chosen.size() < diffs) chosen.add(rnd.nextInt(N));
            for (int k : chosen) a.write(key(k), "perfil atualizado", 3_000_000);
            MerkleTree ta = MerkleTree.build(a, 2, 15), tb = MerkleTree.build(b, 2, 15);
            AntiEntropy.Diff d = AntiEntropy.diff(ta, tb);
            AntiEntropy.Repair r = AntiEntropy.repair(a, b, ta, d.buckets());
            long naive = AntiEntropy.naiveBytes(a) + diffBytes(a, chosen);
            System.out.printf("  %10s %12s %14s %16s %14s %16s%n", fmt(diffs), fmt(d.hashesCompared()), size(d.treeBytes()), fmt(r.keysStreamed()),
                    size(d.treeBytes() + r.bytesStreamed()), size(naive));
        }
        System.out.println("  total ingênuo = mandar chave + hash de todas as chaves, e depois as chaves que diferem");
        System.out.println("  » Poucas diferenças (o caso normal): a árvore troca kilobytes em vez de megabytes.");
        System.out.println("  » Com metade das chaves diferentes, quase toda folha difere e a árvore vira custo extra: aí é melhor copiar tudo.");
    }

    /** Folhas maiores ou menores: memória × reenvio de dados (overstreaming); fanout: idas e voltas. */
    static void scenario4_treeShape() {
        title("Cenário 4 — Formato da árvore (100 mil chaves, 100 diferentes)");
        System.out.printf("  %-18s %8s %12s %10s %10s %14s %18s%n", "árvore", "folhas", "memória", "chaves/folha", "hashes", "idas e voltas", "entradas no reparo");
        int[][] shapes = {{2, 8}, {2, 12}, {2, 15}, {2, 18}, {4, 8}, {16, 4}};
        for (int[] s : shapes) {
            Replica a = load("A", N), b = load("B", N);
            Random rnd = new Random(100);
            java.util.Set<Integer> chosen = new java.util.HashSet<>();
            while (chosen.size() < 100) chosen.add(rnd.nextInt(N));
            for (int k : chosen) a.write(key(k), "perfil atualizado", 3_000_000);
            MerkleTree ta = MerkleTree.build(a, s[0], s[1]), tb = MerkleTree.build(b, s[0], s[1]);
            AntiEntropy.Diff d = AntiEntropy.diff(ta, tb);
            AntiEntropy.Repair r = AntiEntropy.repair(a, b, ta, d.buckets());
            System.out.printf("  %-18s %8s %12s %10.1f %10s %14d %18s%n", "fanout " + s[0] + ", prof. " + s[1], fmt(ta.leaves), size(ta.memoryBytes()),
                    (double) N / ta.leaves, fmt(d.hashesCompared()), d.roundTrips(), fmt(r.keysStreamed()));
        }
        System.out.println("  » Folhas grandes (poucas): árvore pequena, mas cada folha diferente reenvia centenas de chaves certas (overstreaming).");
        System.out.println("  » Fanout maior: menos níveis, menos idas e voltas, mais hashes por nível. 2^16 = 4^8 = 16^4 = 65.536 folhas.");
    }

    /** Premissa de vazão de SHA-256 para estimar tempo a partir dos bytes hasheados (não é medição). */
    static final int HASH_MB_PER_S = 500;

    static double estMs(long bytes) { return bytes / (HASH_MB_PER_S * 1_000_000.0) * 1000; }

    /** O custo escondido: montar a árvore lê tudo. Manter a árvore a cada escrita custa um caminho. */
    static void scenario5_buildCost() {
        title("Cenário 5 — Construir a árvore × mantê-la a cada escrita");
        System.out.printf("  %12s %16s %16s %30s%n", "chaves", "dados hasheados", "construir (est.)", "atualizar 1 escrita (média)");
        for (int n : new int[]{100_000, 1_000_000}) {
            Replica r = load("A", n);
            MerkleTree t = MerkleTree.build(r, 2, 15);
            Random rnd = new Random(5);
            int writes = 20_000;
            long before = t.bytesHashed;
            for (int i = 0; i < writes; i++) {
                String k = key(rnd.nextInt(n));
                r.write(k, "perfil atualizado " + i, 5_000_000 + i);
                t.update(r, k);
            }
            long perWrite = (t.bytesHashed - before) / writes;
            System.out.printf("  %12s %16s %13.1f ms %16.1f µs (%s hasheados)%n", fmt(n), size(before),
                    estMs(before), estMs(perWrite) * 1000, size(perWrite));
        }
        System.out.printf("  (tempos estimados com a premissa de %d MB/s de SHA-256 num núcleo; não são medição)%n", HASH_MB_PER_S);
        System.out.println("  » Construir varre TODOS os dados: no Cassandra, o repair monta a árvore numa \"validation compaction\" que lê o disco inteiro.");
        System.out.println("  » Manter a árvore a cada escrita (Riak AAE) custa só o bucket e o caminho até a raiz: 16 hashes por escrita aqui.");
    }

    /** O reparo precisa decidir qual versão vence. LWW decide pelo timestamp, e o relógio pode mentir. */
    static void scenario6_conflicts() {
        title("Cenário 6 — Conflitos no reparo: last-write-wins e um relógio atrasado");
        Replica a = load("A", 1_000), b = load("B", 1_000);
        for (int i = 0; i < 5; i++) a.write(key(i), "escrito só em A", 1_000_000 + i);
        for (int i = 5; i < 10; i++) b.write(key(i), "escrito só em B", 1_000_000 + i);
        a.clockSkewMs = 2_000;                                            // relógio de A 2 s atrasado
        b.write("carrinho:ana", "1 livro", 1_010_000);                    // cliente escreve em B às 1.010,0 s
        a.write("carrinho:ana", "2 livros", 1_011_000);                   // 1 s depois, em A: carimbo 1.009,0 s
        MerkleTree ta = MerkleTree.build(a, 2, 8), tb = MerkleTree.build(b, 2, 8);
        AntiEntropy.Diff d = AntiEntropy.diff(ta, tb);
        AntiEntropy.Repair r = AntiEntropy.repair(a, b, ta, d.buckets());
        System.out.printf("  %d buckets diferentes · %d versões copiadas de A para B, %d de B para A%n", d.buckets().size(), r.toB(), r.toA());
        System.out.println("  carrinho:ana  em B: \"1 livro\"  carimbo 1.010,0 s (relógio certo)");
        System.out.println("                em A: \"2 livros\" carimbo 1.009,0 s (escrito 1 s DEPOIS, mas o relógio de A está 2 s atrasado)");
        System.out.printf("  depois do reparo, nas duas réplicas: \"%s\"  ← a escrita mais recente se perdeu%n", a.data.get("carrinho:ana").value());
        System.out.println("  » A árvore só descobre ONDE as réplicas diferem. Quem vence é decidido pela regra de conflito.");
        System.out.println("  » LWW confia em relógios. Com vector clocks (exemplo 10), as duas versões seriam vistas como concorrentes e mantidas.");
    }

    // ---------- helpers ----------

    static Replica load(String name, int n) {
        Replica r = new Replica(name);
        for (int i = 0; i < n; i++) r.write(key(i), "perfil " + i + " v1", 1_000);
        return r;
    }

    static String key(int i) {
        return String.format("user:%06d", i);
    }

    static long diffBytes(Replica a, java.util.Set<Integer> keys) {
        long s = 0;
        for (int k : keys) s += a.data.get(key(k)).sizeBytes(key(k));
        return s;
    }

    static String size(long bytes) {
        if (bytes >= 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        if (bytes >= 1024) return String.format("%.1f KB", bytes / 1024.0);
        return bytes + " B";
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
