package systemdesign.partitioning.quorum;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.consistenthashing.ConsistentHashRing;
import systemdesign.partitioning.consistenthashing.HashFunction;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * Demo de replicação com quórum em 6 cenários.
 * Acompanhe a saída junto com docs/partitioning/10-quorum-replication.html.
 */
public class QuorumDemo {

    private static final List<String> NODES = List.of("A", "B", "C", "D", "E");

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_overlapAndReadRepair();
        scenario2_availability();
        scenario3_latency();
        scenario4_staleness();
        scenario5_sloppyQuorum();
        scenario6_conflicts();
    }

    /** R + W > N garante sobreposição; R + W ≤ N, não. */
    static void scenario1_overlapAndReadRepair() {
        title("Cenário 1 — Sobreposição do quórum e read repair (N=3)");
        String key = "pedido:42";

        System.out.println("  a) R=2, W=2 (R + W = 4 > 3)");
        QuorumStore s = store(new QuorumStore.Config(3, 2, 2, false, true), PRINT);
        List<String> p = s.preferenceList(key);
        System.out.printf("     lista de preferência de %s: %s%n", key, p);
        s.replica(p.get(2)).setUp(false);
        System.out.printf("     %s está fora durante a escrita%n", p.get(2));
        s.put(key, "pago", 1, "app");
        s.replica(p.get(2)).setUp(true);
        System.out.printf("     %s volta, sem o valor. A leitura pega %s e %s (as mais rápidas agora):%n", p.get(2), p.get(1), p.get(2));
        s.get(key, List.of(p.get(1), p.get(2)));
        System.out.printf("     depois do read repair, %s tem: %s%n", p.get(2), s.replica(p.get(2)).read(key));

        System.out.println();
        System.out.println("  b) R=1, W=1 (R + W = 2 ≤ 3)");
        QuorumStore weak = store(new QuorumStore.Config(3, 1, 1, false, true), PRINT);
        weak.replica(p.get(1)).setUp(false);
        weak.replica(p.get(2)).setUp(false);
        System.out.printf("     %s e %s estão atrasadas (fora durante a escrita)%n", p.get(1), p.get(2));
        weak.put(key, "pago", 1, "app");
        weak.replica(p.get(1)).setUp(true);
        weak.replica(p.get(2)).setUp(true);
        System.out.printf("     a leitura pega só %s, a mais rápida agora:%n", p.get(2));
        weak.get(key, List.of(p.get(2)));
        System.out.println("     » leu null: a escrita foi confirmada, mas esta leitura não a viu.");
    }

    /** Com f réplicas fora, quem ainda consegue ler e escrever? */
    static void scenario2_availability() {
        title("Cenário 2 — Disponibilidade: réplicas fora × configuração (quórum estrito)");
        record Cfg(int n, int r, int w) {}
        List<Cfg> cfgs = List.of(new Cfg(3, 1, 3), new Cfg(3, 2, 2), new Cfg(3, 3, 1), new Cfg(3, 1, 1), new Cfg(5, 3, 3));
        System.out.printf("  %-14s | %-9s | %-15s | %-15s | %s%n", "N, R, W", "R+W > N?", "0 fora", "1 fora", "2 fora");
        for (Cfg c : cfgs) {
            StringBuilder row = new StringBuilder();
            for (int down = 0; down <= 2; down++) {
                QuorumStore s = store(new QuorumStore.Config(c.n(), c.r(), c.w(), false, false), SILENT);
                String key = "k";
                List<String> p = s.preferenceList(key);
                for (int i = 0; i < down; i++) s.replica(p.get(i)).setUp(false);
                boolean w = s.put(key, "v", 1, "app").ok();
                boolean r = s.get(key).ok();
                row.append(String.format(" | %-15s", (r ? "lê" : "—") + " · " + (w ? "escreve" : "—")));
            }
            System.out.printf("  N=%d R=%d W=%d    | %-9s%s%n", c.n(), c.r(), c.w(), c.r() + c.w() > c.n() ? "sim" : "não", row);
        }
        System.out.print("""
                » Escrever exige N − falhas ≥ W; ler exige N − falhas ≥ R. W=N não aguenta nenhuma falha na escrita.
                » R=2, W=2 com N=3 é o equilíbrio clássico: consistência de quórum e tolera 1 réplica fora.
                » N=5, R=3, W=3 tolera 2 fora, ao custo de guardar 5 cópias.
                """.indent(2));
    }

    /** Esperar K de N respostas: a K-ésima mais rápida. */
    static void scenario3_latency() {
        title("Cenário 3 — Latência: esperar K respostas de N=3 (réplicas com cauda longa)");
        System.out.printf("  %-33s | %8s | %8s | %8s%n", "esperar", "p50", "p99", "p99,9");
        QuorumMath.Percentiles one = QuorumMath.kthFastest(1, 1, 200_000, 9);
        System.out.printf("  %-33s | %5.1f ms | %5.1f ms | %5.1f ms%n", "1 réplica sozinha", one.p50(), one.p99(), one.p999());
        for (int k = 1; k <= 3; k++) {
            QuorumMath.Percentiles p = QuorumMath.kthFastest(3, k, 200_000, 9);
            System.out.printf("  %-33s | %5.1f ms | %5.1f ms | %5.1f ms%n",
                    "a " + k + "ª mais rápida de 3" + (k == 1 ? " (R ou W=1)" : k == 3 ? " (=N)" : ""), p.p50(), p.p99(), p.p999());
        }
        System.out.print("""
                » Com K=1, um soluço numa réplica não importa: outra responde. A cauda some.
                » Com K=N, o quórum espera a PIOR das três: o p99 fica bem acima do de uma réplica sozinha.
                » K=2 de 3 é o meio-termo: tolera uma réplica lenta (ou fora) sem pagar a cauda dela.
                """.indent(2));
    }

    /** Probabilidade de ler dado velho logo depois de uma escrita confirmada. */
    static void scenario4_staleness() {
        title("Cenário 4 — Probabilidade de leitura velha logo após a escrita (N=3)");
        int trials = 200_000;
        System.out.printf("  %-13s | %-10s | %s%n", "R, W", "R+W > N?", "leituras velhas (lendo assim que a escrita confirma)");
        int[][] rw = {{1, 1}, {1, 2}, {2, 1}, {2, 2}, {1, 3}, {3, 1}};
        for (int[] c : rw) {
            double p = QuorumMath.staleProbability(3, c[0], c[1], 0, trials, 11);
            System.out.printf("  R=%d, W=%d      | %-10s | %6.2f%%%n", c[0], c[1], c[0] + c[1] > 3 ? "sim" : "não", 100 * p);
        }
        System.out.printf("%n  R=1, W=1, lendo algum tempo depois da escrita confirmar:%n");
        for (double gap : new double[]{0, 1, 5, 20, 100}) {
            double p = QuorumMath.staleProbability(3, 1, 1, gap, trials, 11);
            System.out.printf("    %5.0f ms depois → %6.2f%% velhas%n", gap, 100 * p);
        }
        System.out.print("""
                » Com R + W > N, zero leituras velhas: é garantia, não probabilidade.
                » Com R + W ≤ N, "consistência eventual" na prática é "consistente quase sempre, depois de
                  alguns milissegundos". Saber esse número (o PBS mede isso) ajuda a decidir se W=1 serve.
                """.indent(2));
    }

    /** Duas das três réplicas fora: quórum estrito falha; sloppy quorum aceita com dicas. */
    static void scenario5_sloppyQuorum() {
        title("Cenário 5 — Sloppy quorum e hinted handoff (N=3, R=2, W=2, duas réplicas fora)");
        String key = "carrinho:7";
        for (boolean sloppy : new boolean[]{false, true}) {
            QuorumStore s = store(new QuorumStore.Config(3, 2, 2, sloppy, true), line -> System.out.println("    " + line));
            List<String> p = s.preferenceList(key);
            s.replica(p.get(1)).setUp(false);
            s.replica(p.get(2)).setUp(false);
            System.out.printf("%n  %s · lista de preferência %s · %s e %s fora%n",
                    sloppy ? "SLOPPY QUORUM" : "QUÓRUM ESTRITO", p, p.get(1), p.get(2));
            s.put(key, "livro", 1, "app");
            if (sloppy) {
                s.replica(p.get(1)).setUp(true);
                s.replica(p.get(2)).setUp(true);
                System.out.printf("  %s e %s voltam. Leitura antes do handoff (pelas réplicas oficiais %s e %s):%n",
                        p.get(1), p.get(2), p.get(2), p.get(1));
                s.get(key, List.of(p.get(2), p.get(1)));
                s.handoff();
            }
            if (sloppy) {
                System.out.printf("  Depois do handoff, as três oficiais: %s=%s, %s=%s, %s=%s%n",
                        p.get(0), s.replica(p.get(0)).read(key), p.get(1), s.replica(p.get(1)).read(key),
                        p.get(2), s.replica(p.get(2)).read(key));
            }
        }
        System.out.print("""

                » Quórum estrito: com 2 das 3 réplicas fora, a escrita falha (disponibilidade < consistência).
                » Sloppy quorum: a escrita vai para os próximos nós do anel, com dicas. Ela é aceita, mas uma
                  leitura pelas réplicas oficiais antes do handoff ainda não vê o valor. Por isso o Dynamo
                  chama isso de quórum "frouxo": R + W > N deixa de garantir a leitura mais recente.
                """.indent(2));
    }

    /** Duas escritas concorrentes no mesmo carrinho: LWW perde uma; vector clock preserva as duas. */
    static void scenario6_conflicts() {
        title("Cenário 6 — Escritas concorrentes no mesmo carrinho: LWW × vector clock");
        System.out.println("  Alice e Bob, na mesma conta da família, leem o carrinho vazio ao mesmo tempo.");
        System.out.println("  Alice adiciona \"livro\" pelo coordenador A; Bob adiciona \"fone\" pelo coordenador B.");

        System.out.println();
        System.out.println("  a) Last-write-wins (timestamps de relógio):");
        Versioned alice = new Versioned("[livro]", 1_000, "A");
        Versioned bob = new Versioned("[fone]", 1_003, "B");
        Versioned winner = alice.compareTo(bob) > 0 ? alice : bob;
        System.out.printf("     versões %s e %s → fica %s · o \"livro\" sumiu sem erro nenhum%n", alice, bob, winner);

        System.out.println();
        System.out.println("  b) Vector clock:");
        VectorClock read = VectorClock.empty();
        VectorClock va = read.increment("A"), vb = read.increment("B");
        System.out.printf("     Alice grava [livro] com %s; Bob grava [fone] com %s%n", va, vb);
        VectorClock.Order o = va.compare(vb);
        System.out.printf("     comparação: %s → o banco guarda as duas versões (siblings)%n", o);
        Set<String> merged = new TreeSet<>(List.of("livro", "fone"));
        VectorClock resolved = va.merge(vb).increment("A");
        System.out.printf("     próxima leitura devolve as duas; a aplicação junta → %s e grava com %s%n", merged, resolved);
        System.out.printf("     %s comparado a %s: %s → a versão resolvida substitui as duas%n", resolved, va, resolved.compare(va));
        System.out.print("""

                » LWW converge sempre, mas escritas concorrentes perdem dados em silêncio, e depende de relógios
                  sincronizados (um relógio adiantado "vence" tudo).
                » Vector clock detecta a concorrência e devolve os dois lados para quem entende o dado juntar.
                  O custo: a aplicação precisa saber resolver conflitos, e o relógio cresce com o número de nós.
                """.indent(2));
    }

    // ---------- helpers ----------

    private static final java.util.function.Consumer<String> PRINT = line -> System.out.println("     " + line);
    private static final java.util.function.Consumer<String> SILENT = line -> {};

    /** Anel com 5 nós (A–E, 100 vnodes) e uma réplica em cada. */
    private static QuorumStore store(QuorumStore.Config cfg, java.util.function.Consumer<String> log) {
        ConsistentHashRing ring = new ConsistentHashRing(HashFunction.md5(), 100);
        List<Replica> replicas = new ArrayList<>();
        for (String n : NODES) {
            ring.addNode(n);
            replicas.add(new Replica(n));
        }
        return new QuorumStore(cfg, ring, replicas, log);
    }
}
