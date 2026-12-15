package systemdesign.partitioning.multiregion;

import static systemdesign.common.Console.title;
import static systemdesign.partitioning.multiregion.Regions.*;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de multi-região em 7 cenários: quatro desenhos (ativo-passivo, multi-líder, dono por região,
 * consenso entre regiões) comparados em latência, conflitos, queda de região, partição, unicidade,
 * leituras velhas e tráfego entre regiões. Acompanhe com docs/partitioning/62-multi-region.html.
 *
 * Os RTTs entre regiões são premissas (ver {@link Regions}); o resto é simulado.
 */
public class MultiRegionDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_latency();
        scenario2_conflicts();
        scenario3_regionDown();
        scenario4_partition();
        scenario5_uniqueness();
        scenario6_staleReads();
        scenario7_traffic();
    }

    /** Quanto demora confirmar uma escrita, para quem está em cada região. */
    static void scenario1_latency() {
        title("Cenário 1 — Latência de escrita por região (RTT SP–VA 120, VA–FR 90, SP–FR 200 ms; premissas)");
        System.out.printf("  %-34s %12s %12s %12s%n", "desenho", "usuário SP", "usuário VA", "usuário FR");
        for (Design d : Design.values()) {
            StringBuilder sb = new StringBuilder(String.format("  %-34s", d.label));
            for (int at = 0; at < N; at++) {
                Random rnd = new Random(10 + at);
                double[] s = new double[10_000];
                for (int i = 0; i < s.length; i++) s[i] = d.writeLatency(at, at, rnd);
                sb.append(String.format(" %9.0f ms", pct(s, 50)));
            }
            System.out.println(sb);
        }
        System.out.println();
        System.out.println("  dono por região, usuário de SP viajando (escreve na própria linha, que mora em SP):");
        Random rnd = new Random(3);
        for (int at = 0; at < N; at++) {
            double[] s = new double[10_000];
            for (int i = 0; i < s.length; i++) s[i] = Design.DONO_POR_REGIAO.writeLatency(at, SP, rnd);
            System.out.printf("    estando em %s: %4.0f ms%n", NAME[at], pct(s, 50));
        }
        System.out.println("  » Multi-líder é o único com escrita local para todos. O consenso cobra até duas travessias");
        System.out.println("    (cliente → líder e líder → réplica mais próxima): de SP, ~210 ms por escrita.");
    }

    /** Curtidas num post viral: incrementos concorrentes em três regiões. */
    static void scenario2_conflicts() {
        title("Cenário 2 — Multi-líder: um contador de curtidas em 3 regiões por 60 s");
        System.out.printf("  %-30s %10s %12s %12s %14s%n", "curtidas/s por região", "reais", "LWW final", "perdidas", "G-Counter");
        double[] noSkew = {0, 0, 0};
        for (double rate : new double[]{1, 10, 100}) {
            MultiLeader.Result r = MultiLeader.likes(rate, 60, noSkew, -1, 0, 0, 21);
            System.out.printf("  %-30s %10s %12s %11.1f%% %14s%n", fmt(rate), fmt(r.trueCount()), fmt(r.lwwFinal()),
                    100.0 * (r.trueCount() - r.lwwFinal()) / r.trueCount(), fmt(r.crdtFinal()) + (r.crdtConverged() ? " ✓" : " ✗"));
        }
        System.out.println();
        System.out.println("  com o relógio de FR 100 ms atrasado (10 curtidas/s por região):");
        MultiLeader.Result skew = MultiLeader.likes(10, 60, new double[]{0, 0, -100}, -1, 0, 0, 21);
        MultiLeader.Result base = MultiLeader.likes(10, 60, noSkew, -1, 0, 0, 21);
        System.out.printf("    LWW sem deslocamento: %s de %s · com FR atrasada: %s de %s · G-Counter: %s nos dois%n",
                fmt(base.lwwFinal()), fmt(base.trueCount()), fmt(skew.lwwFinal()), fmt(skew.trueCount()), fmt(skew.crdtFinal()));
        System.out.println("  » LWW não é \"o último vence\": é \"o maior carimbo vence\". Cada incremento que não viu o");
        System.out.println("    anterior apaga uma curtida. Um CRDT de contador soma as parcelas e não perde nenhuma.");
    }

    /** VA cai por 2 minutos. */
    static void scenario3_regionDown() {
        title("Cenário 3 — Queda da região VA de t=60 s a t=180 s (escritas de usuários de SP e FR na janela)");
        System.out.printf("  %-34s %10s %10s %10s %26s%n", "desenho", "tentadas", "aceitas", "recusadas", "confirmadas e perdidas");
        for (Design d : Design.values()) {
            Failures.Outcome o = Failures.regionDown(d, 31);
            System.out.printf("  %-34s %10s %10s %10s %26s%n", d.label, fmt(o.attempted()), fmt(o.accepted()), fmt(o.rejected()), fmt(o.lost()));
        }
        System.out.println("  recusadas: ativo-passivo até a promoção (40 s); dono por região, as linhas cuja dona é VA;");
        System.out.println("  consenso, só os 5 s da eleição. Perdidas: confirmadas e ainda não copiadas para fora de VA.");
        System.out.println("  » No multi-líder e no dono por região, as perdidas são escritas feitas EM VA: voltam se o disco de VA voltar.");
        System.out.println("    No ativo-passivo, a réplica promovida já aceitou escritas novas por cima: as que ficaram em VA são descartadas.");
        System.out.println("  » Consenso confirma só com maioria: tudo o que foi confirmado já tinha cópia fora de VA.");
    }

    /** FR fica isolada por 2 minutos. */
    static void scenario4_partition() {
        title("Cenário 4 — Partição: FR isolada de SP e VA de t=60 s a t=180 s");
        System.out.printf("  %-34s %10s %10s %10s %28s%n", "desenho", "tentadas", "aceitas", "recusadas", "linhas escritas dos 2 lados");
        for (Design d : Design.values()) {
            Failures.Outcome o = Failures.partition(d, 41);
            System.out.printf("  %-34s %10s %10s %10s %28s%n", d.label, fmt(o.attempted()), fmt(o.accepted()), fmt(o.rejected()), fmt(o.conflicting()));
        }
        System.out.println("  » Multi-líder aceita tudo, e paga depois: as linhas escritas dos dois lados divergem até a rede");
        System.out.println("    voltar, e então LWW descarta um dos lados. É o \"A\" do CAP: disponível, não consistente.");
        System.out.println("  » Os outros três recusam quem está do lado errado da partição: são o \"C\".");
    }

    /** Dois cadastros com o mesmo nome em regiões diferentes. */
    static void scenario5_uniqueness() {
        title("Cenário 5 — Nome de usuário único: 10.000 disputas, o mesmo nome tentado em duas regiões");
        System.out.printf("  %-40s %14s %18s%n", "intervalo entre as duas tentativas", "nomes duplos", "");
        for (double gap : new double[]{100, 1000, 10_000}) {
            int dup = MultiLeader.duplicateUsernames(10_000, gap, 51);
            System.out.printf("  multi-líder, até %-23s %14s%n", fmt(gap) + " ms", fmt(dup));
        }
        Random rnd = new Random(52);
        double[] lat = new double[10_000];
        for (int i = 0; i < lat.length; i++) {
            int at = rnd.nextInt(N), owner = rnd.nextInt(N);      // dona do nome = hash(nome) % 3
            lat[i] = (at == owner ? 0 : rtt(at, owner, rnd)) + Design.LOCAL_COMMIT;
        }
        System.out.printf("  dona por hash do nome: 0 duplos · cadastro p50 %.0f ms, p99 %.0f ms%n", pct(lat, 50), pct(lat, 99));
        Random r2 = new Random(53);
        double[] cl = new double[10_000];
        for (int i = 0; i < cl.length; i++) cl[i] = Design.CONSENSO.writeLatency(r2.nextInt(N), 0, r2);
        System.out.printf("  consenso: 0 duplos · cadastro p50 %.0f ms, p99 %.0f ms%n", pct(cl, 50), pct(cl, 99));
        System.out.println("  » Uma regra global (único, saldo ≥ 0) não se checa com uma cópia local. Ou ela tem um dono,");
        System.out.println("    ou passa por consenso. Multi-líder serve para o que pode ser mesclado depois.");
    }

    /** Ler numa região logo depois de escrever em outra. */
    static void scenario6_staleReads() {
        title("Cenário 6 — Leitura velha: ler em outra região X ms depois da escrita (replicação assíncrona)");
        System.out.printf("  %-14s %14s %14s %14s%n", "X", "VA → FR", "VA → SP", "SP → FR");
        for (double x : new double[]{10, 50, 100, 150, 250}) {
            System.out.printf("  %-14s %13.1f%% %13.1f%% %13.1f%%%n", fmt(x) + " ms", 100 * MultiLeader.staleFraction(VA, FR, x, 20_000, 61),
                    100 * MultiLeader.staleFraction(VA, SP, x, 20_000, 62), 100 * MultiLeader.staleFraction(SP, FR, x, 20_000, 63));
        }
        System.out.println("  » Um usuário que posta em SP e, 50 ms depois, é atendido em FR (roaming, failover de DNS)");
        System.out.printf("    não vê o próprio post em %.0f%% das vezes. Fixar o usuário na região de casa resolve (exemplo 27).%n",
                100 * MultiLeader.staleFraction(SP, FR, 50, 20_000, 64));
    }

    /** Quanto cada escrita atravessa entre regiões (modelo). */
    static void scenario7_traffic() {
        title("Cenário 7 — Tráfego entre regiões por escrita de 1 KB (modelo; usuários igualmente distribuídos)");
        // ativo-passivo: 2/3 dos clientes mandam a escrita à primária; a primária copia para 2 regiões
        double ap = 2.0 / 3 * 1 + 2;
        double ml = 2;                                   // cada escrita vai para as outras 2 regiões
        double home = 0.1 * 1 + 2;                       // 10% de escritas fora de casa + cópia para leitura local
        double cons = 2.0 / 3 * 1 + 2 + 2 * 0.05;        // cliente → líder, append para 2 réplicas, 2 acks de ~50 B
        System.out.printf("  %-34s %10s %22s%n", "desenho", "KB/escrita", "1 bilhão de escritas/mês");
        for (Object[] row : new Object[][]{{Design.ATIVO_PASSIVO, ap}, {Design.MULTI_LIDER, ml}, {Design.DONO_POR_REGIAO, home}, {Design.CONSENSO, cons}}) {
            double kb = (double) row[1];
            System.out.printf("  %-34s %10.2f %19.2f TB%n", ((Design) row[0]).label, kb, kb * 1e9 / 1024 / 1024 / 1024);
        }
        System.out.println("  » Replicar para todas as regiões é o grosso do custo em todos os desenhos; transferência entre");
        System.out.println("    regiões costuma ser cobrada por GB (premissa: verifique a tabela do seu provedor).");
    }

    // ---------- helpers ----------

    static double pct(double[] v, double p) {
        double[] s = v.clone();
        Arrays.sort(s);
        return s[(int) Math.min(s.length - 1, Math.floor(p / 100 * s.length))];
    }

    static String fmt(double v) {
        return v == Math.floor(v) ? String.format("%,d", (long) v) : String.format("%,.1f", v);
    }
}
