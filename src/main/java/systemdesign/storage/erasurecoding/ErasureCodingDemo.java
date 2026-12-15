package systemdesign.storage.erasurecoding;

import static systemdesign.common.Console.title;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de erasure coding × replicação em 9 cenários.
 * Acompanhe a saída junto com docs/storage/40-erasure-coding.html.
 */
public class ErasureCodingDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_upClose();
        scenario2_everyLossPattern();
        scenario3_overheadTable();
        scenario4_lrc();
        scenario5_durability();
        scenario6_repairTraffic();
        scenario7_readLatency();
        scenario8_cpu();
        scenario9_hotCold();
    }

    /** RS(4,2) num texto de 12 bytes: dá para ver cada byte. */
    static void scenario1_upClose() {
        title("Cenário 1 — De perto: RS(4,2) sobre \"SYSTEMDESIGN\" (12 bytes → 4 fragmentos de dados + 2 de paridade)");
        ErasureCode rs = ErasureCode.reedSolomon(4, 2);
        byte[] data = "SYSTEMDESIGN".getBytes(StandardCharsets.US_ASCII);
        byte[][] shards = rs.encode(data);
        System.out.println("  linhas de paridade (matriz de Cauchy em GF(256)):");
        for (int r = 4; r < 6; r++) System.out.printf("    P%d = %s%n", r - 4, rowFormula(rs.rows[r]));
        for (int i = 0; i < rs.n(); i++) {
            System.out.printf("  %-3s %s%s%n", label(rs, i), hex(shards[i]), i < 4 ? "   \"" + new String(shards[i], StandardCharsets.US_ASCII) + "\"" : "");
        }
        byte[][] damaged = shards.clone();
        damaged[1] = null;
        damaged[3] = null;
        System.out.println("  perdemos D1 e D3 (dois discos de dados):");
        ErasureCode.Rebuild r = rs.reconstruct(damaged);
        System.out.printf("  lê %s, inverte a submatriz 4×4 e recalcula: D1 = %s \"%s\", D3 = %s \"%s\"%n",
                labels(rs, r.rowsRead()), hex(r.shards()[1]), new String(r.shards()[1], StandardCharsets.US_ASCII),
                hex(r.shards()[3]), new String(r.shards()[3], StandardCharsets.US_ASCII));
        System.out.printf("  texto reconstruído: \"%s\"%n", new String(rs.join(r.shards(), data.length), StandardCharsets.US_ASCII));
        System.out.println("  » Guardar 6 fragmentos de 3 bytes = 18 bytes para 12 de dado (1,5×), e quaisquer 2 podem sumir.");
    }

    /** Testa TODAS as combinações de perda num arquivo de 1 MB. */
    static void scenario2_everyLossPattern() {
        title("Cenário 2 — Todas as combinações de perda, num arquivo de 1 MB");
        byte[] file = new byte[1 << 20];
        new Random(40).nextBytes(file);
        System.out.printf("  %-16s %18s %26s%n", "esquema", "perdas testadas", "reconstruídas byte a byte");
        for (Object[] c : new Object[][]{{ErasureCode.replication(3), 2}, {ErasureCode.replication(3), 3},
                {ErasureCode.xorParity(4), 1}, {ErasureCode.xorParity(4), 2},
                {ErasureCode.reedSolomon(6, 3), 3}, {ErasureCode.reedSolomon(6, 3), 4}}) {
            ErasureCode code = (ErasureCode) c[0];
            int losses = (int) c[1];
            byte[][] shards = code.encode(file);
            int total = 0, ok = 0;
            for (int[] lost : combinations(code.n(), losses)) {
                total++;
                byte[][] d = shards.clone();
                for (int i : lost) d[i] = null;
                try {
                    ErasureCode.Rebuild r = code.reconstruct(d);
                    boolean same = Arrays.equals(code.join(r.shards(), file.length), file);
                    for (int i : lost) same &= Arrays.equals(r.shards()[i], shards[i]);
                    if (same) ok++;
                } catch (IllegalStateException e) {
                    // fragmentos insuficientes
                }
            }
            System.out.printf("  %-16s %10d de %d %19d de %d%n", code, losses, code.n(), ok, total);
        }
        System.out.println("  » RS(6,3): as 84 combinações de 3 perdas voltam idênticas; nenhuma das 126 de 4 perdas volta.");
        System.out.println("  » Não importa QUAIS fragmentos sumiram, só QUANTOS: qualquer 6 dos 9 bastam.");
    }

    /** Espaço × perdas toleradas, conferido testando todas as combinações. */
    static void scenario3_overheadTable() {
        title("Cenário 3 — Espaço × perdas toleradas (perdas conferidas testando todas as combinações)");
        System.out.printf("  %-16s %6s %10s %12s %22s%n", "esquema", "discos", "espaço", "a mais", "perdas toleradas (todas)");
        for (ErasureCode c : List.of(ErasureCode.replication(2), ErasureCode.replication(3), ErasureCode.xorParity(4),
                ErasureCode.reedSolomon(4, 2), ErasureCode.reedSolomon(6, 3), ErasureCode.reedSolomon(10, 4),
                ErasureCode.reedSolomon(17, 3), ErasureCode.lrc(12, 2, 2))) {
            System.out.printf("  %-16s %6d %9.2f× %11.0f%% %22d%n", c, c.n(), c.storageFactor(), 100 * (c.storageFactor() - 1), toleratedLosses(c));
        }
        System.out.println("  » RS(10,4) tolera o dobro de perdas da replicação 3× usando menos da metade do espaço (1,4× contra 3×).");
        System.out.println("  » O preço não é espaço: é reparo, leitura e CPU (próximos cenários).");
    }

    /** LRC: reparo barato da falha mais comum (um disco) em troca de tolerância. */
    static void scenario4_lrc() {
        title("Cenário 4 — LRC(12,2,2) do Azure × RS(12,4): mesmo espaço (1,33×)");
        ErasureCode lrc = ErasureCode.lrc(12, 2, 2), rs = ErasureCode.reedSolomon(12, 4);
        byte[] file = new byte[1 << 20];
        new Random(41).nextBytes(file);
        byte[][] ls = lrc.encode(file), rss = rs.encode(file);
        byte[][] l1 = ls.clone();
        l1[3] = null;
        int[] localRead = lrc.repairLocal(l1, 3);
        boolean okLocal = Arrays.equals(l1[3], ls[3]);
        byte[][] r1 = rss.clone();
        r1[3] = null;
        ErasureCode.Rebuild rr = rs.reconstruct(r1);
        System.out.printf("  um disco de dados perdido: LRC lê %d fragmentos (o grupo local: %s) → %s; RS(12,4) lê %d%n",
                localRead.length, labels(lrc, localRead), okLocal ? "idêntico" : "ERRO", rr.rowsRead().length);
        System.out.printf("  %-16s %20s %20s %20s%n", "", "3 perdas quaisquer", "4 perdas quaisquer", "reparo de 1 disco");
        for (ErasureCode c : List.of(lrc, rs)) {
            int[] three = countRecoverable(c, 3), four = countRecoverable(c, 4);
            System.out.printf("  %-16s %13d de %-5d %13d de %-5d %14d lidos%n", c, three[0], three[1], four[0], four[1], c == lrc ? localRead.length : rr.rowsRead().length);
        }
        System.out.println("  as combinações de 4 perdas que o LRC não aguenta (grupo local = 6 dados + a paridade local):");
        java.util.Map<String, Integer> bad = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        for (int[] lost : combinations(lrc.n(), 4)) {
            boolean[] avail = new boolean[lrc.n()];
            Arrays.fill(avail, true);
            for (int i : lost) avail[i] = false;
            if (lrc.recoverable(avail)) continue;
            int g0 = 0, g1 = 0, gl = 0;
            for (int i : lost) {
                if (lrc.localGroup[i] == 0) g0++; else if (lrc.localGroup[i] == 1) g1++; else gl++;
            }
            bad.merge(Math.max(g0, g1) + " num grupo, " + Math.min(g0, g1) + " no outro, " + gl + " globais", 1, Integer::sum);
        }
        bad.forEach((k, v) -> System.out.printf("    %-36s %4d%n", k, v));
        System.out.println("  » A falha comum (um disco) custa metade da leitura no LRC. Em troca, ele não tolera TODAS as combinações de 4 perdas.");
        System.out.println("  » As que falham concentram perdas num grupo: lá sobram menos equações (1 local + 2 globais) que fragmentos perdidos.");
        System.out.println("  » As 13 de \"2 + 2\" falham pelos NOSSOS coeficientes (Cauchy comum). O Azure escolhe coeficientes para só falhar");
        System.out.println("    o que é impossível pela teoria; sem essas 13, seriam 1.568 de 1.820 (86%), o número publicado por eles.");
    }

    /** Durabilidade: fórmula conferida por Monte Carlo, depois aplicada aos valores reais. */
    static void scenario5_durability() {
        title("Cenário 5 — Durabilidade: probabilidade de perder dados num ano");
        double afr = 0.40, mttr = 24 * 20.0;
        System.out.printf("  conferindo a fórmula (discos ruins de propósito: AFR %.0f%%, reparo de %.0f dias, 200 mil grupos, 1 ano):%n", afr * 100, mttr / 24);
        System.out.printf("  %-16s %14s %18s %22s%n", "esquema", "Monte Carlo", "cadeia de Markov", "aproximação clássica");
        for (ErasureCode c : List.of(ErasureCode.replication(2), ErasureCode.replication(3), ErasureCode.xorParity(4), ErasureCode.reedSolomon(4, 2))) {
            double mc = Durability.monteCarloLossFraction(c.n(), c.parity(), afr, mttr, 1, 200_000, 7);
            double f = Durability.annualLossProbability(c.n(), c.parity(), afr, mttr);
            double ap = Durability.annualLossProbabilityApprox(c.n(), c.parity(), afr, mttr);
            System.out.printf("  %-16s %13.3f%% %17.3f%% %21.3f%%%n", c, 100 * mc, 100 * f, 100 * ap);
        }
        System.out.println("  » A cadeia de Markov bate com a simulação (o resto da diferença: o ano começa com todos os discos bons).");
        System.out.println("    A aproximação clássica exagera a perda quando o reparo não é muito mais rápido que as falhas; nos casos reais, coincide.");
        System.out.println();
        System.out.println("  valores realistas (AFR 2%, discos independentes), pela cadeia de Markov:");
        System.out.printf("  %-16s %24s %10s %24s %10s%n", "esquema", "perda/ano, reparo 24 h", "noves", "perda/ano, reparo 72 h", "noves");
        for (ErasureCode c : List.of(ErasureCode.replication(2), ErasureCode.replication(3), ErasureCode.xorParity(4),
                ErasureCode.reedSolomon(6, 3), ErasureCode.reedSolomon(10, 4), ErasureCode.reedSolomon(17, 3))) {
            double p24 = Durability.annualLossProbability(c.n(), c.parity(), 0.02, 24);
            double p72 = Durability.annualLossProbability(c.n(), c.parity(), 0.02, 72);
            System.out.printf("  %-16s %24s %10.1f %24s %10.1f%n", c, sci(p24), Durability.nines(p24), sci(p72), Durability.nines(p72));
        }
        System.out.println("  » Um fragmento a mais de paridade multiplica a durabilidade por milhares de vezes: de 2× para 3×, de 2,2 × 10^-6 para 1,9 × 10^-10.");
        System.out.println("  » RS(17,3) guarda 1,18× e é mais durável que a replicação 3× (3×): durabilidade vem de QUANTAS perdas se tolera e de reparar rápido.");
        System.out.println("  » Reparo 3× mais lento custa ~3^m: em RS(10,4), 81× menos durável. Reparar rápido importa tanto quanto ter paridade.");
        System.out.println("  » A fórmula supõe falhas independentes. Rack, energia e lote de discos defeituoso correlacionam falhas:");
        System.out.println("    por isso os fragmentos vão para racks (e zonas) diferentes, e os números reais são bem piores que estes.");
    }

    /** Quanto se lê e transfere para reconstruir um disco de 16 TB. */
    static void scenario6_repairTraffic() {
        title("Cenário 6 — Reparo: reconstruir um disco de 16 TB que morreu");
        System.out.printf("  %-24s %18s %22s%n", "esquema", "fragmentos lidos", "lido e transferido");
        Object[][] rows = {{"replicação 3×", 1}, {"XOR 4+1", 4}, {"RS(6,3)", 6}, {"RS(10,4)", 10}, {"RS(17,3)", 17}, {"RS(12,4)", 12}, {"LRC(12,2,2), dado", 6}, {"LRC(12,2,2), global", 12}};
        for (Object[] r : rows) {
            int k = (int) r[1];
            System.out.printf("  %-24s %18d %19d TB%n", r[0], k, 16 * k);
        }
        System.out.println("  medido na demo (arquivo de 1 MB, perdendo um fragmento de dados):");
        byte[] file = new byte[1 << 20];
        new Random(42).nextBytes(file);
        for (ErasureCode c : List.of(ErasureCode.replication(3), ErasureCode.reedSolomon(10, 4))) {
            byte[][] s = c.encode(file);
            byte[][] d = s.clone();
            d[0] = null;
            ErasureCode.Rebuild r = c.reconstruct(d);
            long read = (long) r.rowsRead().length * s[0].length;
            System.out.printf("    %-16s reconstrói %s KB lendo %s KB%n", c, fmt(s[0].length / 1024), fmt(read / 1024));
        }
        System.out.println("  » Replicação copia o que perdeu. RS(k, m) precisa ler k vezes o que perdeu: 10× mais rede no RS(10,4).");
        System.out.println("  » É por isso que reparo é o custo escondido do erasure coding, e por isso o LRC existe.");
    }

    /** A k-ésima resposta mais rápida: a cauda de vários nós. */
    static void scenario7_readLatency() {
        title("Cenário 7 — Latência de leitura (200 mil leituras; cada nó: ~5 ms, 1% de chance de +50 a 300 ms)");
        ReadLatency lat = new ReadLatency(43);
        System.out.printf("  %-44s %10s %10s %10s%n", "estratégia", "p50", "p99", "p99,9");
        Object[][] cases = {{"replicação 3×: lê 1 réplica", 1, 1, 0}, {"replicação 3×: pede 2, usa a primeira", 2, 1, 0},
                {"RS(10,4): pede os 10 de dados", 10, 10, 0}, {"RS(10,4): pede 12, usa os 10 primeiros", 12, 10, 0},
                {"RS(10,4): pede os 14, usa os 10 primeiros", 14, 10, 0}, {"RS(10,4) degradado: 1 nó fora, pede 11", 11, 10, 1}};
        for (Object[] c : cases) {
            double[] p = lat.percentiles((int) c[1], (int) c[2], (int) c[3], 200_000);
            System.out.printf("  %-44s %8.1f ms %8.1f ms %8.1f ms%n", c[0], p[0], p[1], p[2]);
        }
        System.out.println("  » Esperar 10 nós é esperar o pior dos 10: o p99 vira o normal. Pedir 2 a mais corta a cauda.");
        System.out.println("  » Com 1 nó fora e 11 pedidos, a latência é a mesma: o custo da leitura degradada é ler paridade e decodificar (CPU).");
    }

    /** CPU: GF(256) é barato, mas não é de graça. */
    static void scenario8_cpu() {
        title("Cenário 8 — CPU: codificar e reconstruir 64 MB com RS(10,4) (trabalho contado, não cronometrado)");
        int k = 10, m = 4, lost = 4;
        ErasureCode rs = ErasureCode.reedSolomon(k, m);
        byte[] file = new byte[64 << 20];
        new Random(44).nextBytes(file);
        byte[][] s = rs.encode(file);
        byte[][] d = s.clone();
        d[0] = null; d[3] = null; d[7] = null; d[9] = null;
        ErasureCode.Rebuild r = rs.reconstruct(d);
        boolean same = Arrays.equals(rs.join(r.shards(), file.length), file);
        long shardLen = s[0].length;
        long encMul = (long) m * k * shardLen;          // cada byte de paridade: k multiplicações em GF(256)
        long recMul = (long) lost * k * shardLen;       // cada byte perdido: k multiplicações sobre os k sobreviventes lidos
        System.out.printf("  fragmento: %,d bytes · codificar: %,d multiplicações GF(256) (%.1f por byte do arquivo)%n",
                shardLen, encMul, encMul / (double) file.length);
        System.out.printf("  reconstruir 4 fragmentos perdidos: lê %d fragmentos, %,d multiplicações (%.1f por byte do arquivo) · resultado %s%n",
                k, recMul, recMul / (double) file.length, same ? "idêntico" : "ERRO");
        System.out.println("  » O custo cresce com m (codificar) e com o número de perdidos (reconstruir); replicação faria 0 multiplicações.");
        System.out.println("  » Java puro com tabela de multiplicação. Bibliotecas reais (ISA-L, klauspost/reedsolomon) usam SIMD e passam de GB/s.");
        System.out.println("  » Replicação não gasta CPU: é só copiar.");
    }

    /** Espaço bruto para 1 PB: quente replicado, frio codificado. */
    static void scenario9_hotCold() {
        title("Cenário 9 — 1 PB de dados: quanto disco bruto cada escolha pede (discos de 16 TB)");
        System.out.printf("  %-44s %12s %10s%n", "", "bruto", "discos");
        Object[][] rows = {{"tudo em replicação 3×", 3.0}, {"tudo em RS(10,4)", 1.4}, {"tudo em RS(17,3)", 20.0 / 17},
                {"10% quente em 3× + 90% frio em RS(10,4)", 0.1 * 3 + 0.9 * 1.4}};
        for (Object[] r : rows) {
            double pb = (double) r[1];
            System.out.printf("  %-44s %9.2f PB %10.0f%n", r[0], pb, Math.ceil(pb * 1000 / 16));
        }
        System.out.println("  » O dado quente (lido o tempo todo, pequeno) fica replicado: leitura de 1 nó e reparo barato.");
        System.out.println("  » O frio (a maior parte, quase nunca lido) vai para erasure coding: metade dos discos.");
    }

    // ---------- helpers ----------

    static int toleratedLosses(ErasureCode c) {
        int t = 0;
        while (t < c.n()) {
            int[] r = countRecoverable(c, t + 1);
            if (r[0] != r[1]) break;
            t++;
        }
        return t;
    }

    static int[] countRecoverable(ErasureCode c, int losses) {
        int ok = 0, total = 0;
        for (int[] lost : combinations(c.n(), losses)) {
            total++;
            boolean[] avail = new boolean[c.n()];
            Arrays.fill(avail, true);
            for (int i : lost) avail[i] = false;
            if (c.recoverable(avail)) ok++;
        }
        return new int[]{ok, total};
    }

    static List<int[]> combinations(int n, int r) {
        List<int[]> out = new ArrayList<>();
        int[] idx = new int[r];
        for (int i = 0; i < r; i++) idx[i] = i;
        if (r > n) return out;
        while (true) {
            out.add(idx.clone());
            int i = r - 1;
            while (i >= 0 && idx[i] == n - r + i) i--;
            if (i < 0) return out;
            idx[i]++;
            for (int j = i + 1; j < r; j++) idx[j] = idx[j - 1] + 1;
        }
    }

    static String label(ErasureCode c, int i) {
        if (c.localGroup != null) {
            if (i < c.k) return "D" + i;
            if (c.localGroup[i] >= 0) return "L" + c.localGroup[i];
            return "G" + (i - c.k - 2);
        }
        return i < c.k ? "D" + i : "P" + (i - c.k);
    }

    static String labels(ErasureCode c, int[] idx) {
        StringBuilder sb = new StringBuilder();
        for (int i : idx) sb.append(sb.length() == 0 ? "" : " ").append(label(c, i));
        return "[" + sb + "]";
    }

    static String rowFormula(int[] row) {
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < row.length; j++) sb.append(j == 0 ? "" : " + ").append(String.format("%02X·D%d", row[j], j));
        return sb.toString();
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X ", x & 0xff));
        return sb.toString().trim();
    }

    static String sci(double p) {
        int e = (int) Math.floor(Math.log10(p));
        return String.format("%.1f × 10^%d", p / Math.pow(10, e), e);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
