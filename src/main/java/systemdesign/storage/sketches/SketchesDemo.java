package systemdesign.storage.sketches;

import static systemdesign.common.Console.title;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Demo de HyperLogLog e Count-Min Sketch em 7 cenários.
 * Acompanhe a saída junto com docs/storage/23-hyperloglog-count-min.html.
 */
public class SketchesDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_hllStepByStep();
        scenario2_hllPrecision();
        scenario3_hllCardinalities();
        scenario4_hllMerge();
        scenario5_cmsBasics();
        scenario6_cmsSizing();
        scenario7_topK();
    }

    /** 16 registradores: cada elemento escolhe um registrador e oferece um rank. */
    static void scenario1_hllStepByStep() {
        title("Cenário 1 — HyperLogLog bit a bit (p = 4: 16 registradores)");
        HyperLogLog hll = new HyperLogLog(4);
        String[] words = {"gato", "cachorro", "peixe", "coelho", "papagaio", "gato", "hamster", "tartaruga", "gato", "cavalo"};
        System.out.println("  elemento       hash (64 bits: 4 de índice | resto)                                  reg  rank");
        for (String w : words) {
            long h = Hash64.hash(w, Hash64.SEED_1);
            String bits = String.format("%64s", Long.toBinaryString(h)).replace(' ', '0');
            int idx = hll.index(h), r = hll.rank(h);
            int before = hll.register(idx);
            hll.add(w);
            System.out.printf("  %-12s  %s|%s  %3d  %4d  %s%n", w, bits.substring(0, 4), bits.substring(4, 40) + "…", idx, r,
                    r > before ? "M[" + idx + "]: " + before + " → " + r : "M[" + idx + "] já era " + before + (w.equals("gato") && before > 0 ? " (repetido: nada muda)" : ""));
        }
        StringBuilder regs = new StringBuilder();
        for (int i = 0; i < 16; i++) regs.append(hll.register(i)).append(i < 15 ? " " : "");
        System.out.printf("  registradores: [%s]%n", regs);
        System.out.printf("  estimativa: %.1f (bruta, só a média harmônica: %.1f; registradores zerados: %d) · real: 8 distintos%n",
                hll.estimate(), hll.rawEstimate(), hll.zeroRegisters());
        System.out.println("  » \"gato\" entrou 3 vezes e conta como 1: o hash é o mesmo, o rank é o mesmo, o máximo não muda.");
        System.out.println("  » Com tantos registradores ainda em 0, vale a correção de linear counting: 16·ln(16 / zerados).");
    }

    /** Erro × memória: 1 milhão de distintos, precisões de 4 a 16, média de 20 conjuntos diferentes. */
    static void scenario2_hllPrecision() {
        title("Cenário 2 — Precisão × memória (1 milhão de distintos, 20 conjuntos de chaves diferentes)");
        int n = 1_000_000, runs = 20;
        System.out.printf("  %3s %8s %10s %14s %14s %16s%n", "p", "m", "memória", "erro teórico", "erro medido", "pior das 20");
        for (int p = 4; p <= 16; p += 2) {
            double sumSq = 0, worst = 0;
            for (int run = 0; run < runs; run++) {
                HyperLogLog hll = new HyperLogLog(p);
                for (int i = 0; i < n; i++) hll.add("r" + run + "-user-" + i);
                double rel = (hll.estimate() - n) / n;
                sumSq += rel * rel;
                worst = Math.max(worst, Math.abs(rel));
            }
            double rmse = Math.sqrt(sumSq / runs);
            System.out.printf("  %3d %8s %10s %13.2f%% %13.2f%% %15.2f%%%n", p, fmt(1L << p), bytes(new HyperLogLog(p).sizeInBytes()),
                    100 * HyperLogLog.standardError(p), 100 * rmse, 100 * worst);
        }
        long raw = 0;
        for (int i = 0; i < n; i++) raw += ("user-" + i).getBytes(StandardCharsets.UTF_8).length;
        System.out.printf("  um HashSet com o 1 milhão de chaves: só o texto delas já ocupa %s (fora a estrutura)%n", bytes(raw));
        System.out.println("  erro medido = raiz do erro quadrático médio nas 20 execuções (comparável ao erro padrão teórico)");
        System.out.println("  » 4x mais registradores = metade do erro. Com p = 14 (12 KB, o padrão do Redis), ~0,8%.");
    }

    /** A mesma estrutura de 12 KB para 10 ou para 10 milhões: o erro relativo fica parecido. */
    static void scenario3_hllCardinalities() {
        title("Cenário 3 — De 10 a 10 milhões de distintos com os mesmos 12 KB (p = 14)");
        System.out.printf("  %12s %14s %10s %16s %12s%n", "real", "estimativa", "erro", "fórmula bruta", "erro bruta");
        long[] marks = {10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000};
        HyperLogLog hll = new HyperLogLog(14);
        long added = 0;
        for (long mark : marks) {
            while (added < mark) hll.add("visitante-" + added++);
            double e = hll.estimate(), raw = hll.rawEstimate();
            System.out.printf("  %12s %14s %9.2f%% %16s %11.1f%%%n", fmt(mark), fmt(Math.round(e)), 100 * (e - mark) / mark,
                    fmt(Math.round(raw)), 100 * (raw - mark) / mark);
        }
        System.out.println("  » Com poucos elementos, quase todo registrador está em 0 e a fórmula bruta erra feio (11.821 para 10: é α·m quando todos estão em 0).");
        System.out.println("    O linear counting conserta essa faixa; o HLL++ do Google ainda corrige um viés na transição.");
    }

    /** Visitantes únicos por dia; a semana é o merge, não a soma. */
    static void scenario4_hllMerge() {
        title("Cenário 4 — Merge: visitantes únicos da semana a partir de 7 HLLs diários");
        Random rnd = new Random(4);
        HyperLogLog week = new HyperLogLog(14);
        Set<Integer> exactWeek = new HashSet<>();
        long sumOfDays = 0;
        String[] days = {"seg", "ter", "qua", "qui", "sex", "sáb", "dom"};
        for (String day : days) {
            HyperLogLog d = new HyperLogLog(14);
            Set<Integer> exactDay = new HashSet<>();
            for (int i = 0; i < 300_000; i++) {
                int user = rnd.nextDouble() < 0.6 ? rnd.nextInt(200_000) : 200_000 + rnd.nextInt(2_000_000);  // fiéis + ocasionais
                d.add("user-" + user);
                exactDay.add(user);
            }
            exactWeek.addAll(exactDay);
            sumOfDays += exactDay.size();
            week = week.merge(d);
            System.out.printf("  %s: %s únicos (HLL: %s)%n", day, fmt(exactDay.size()), fmt(Math.round(d.estimate())));
        }
        System.out.printf("  soma dos 7 dias: %s  ← conta o mesmo visitante várias vezes%n", fmt(sumOfDays));
        System.out.printf("  únicos da semana (exato): %s · merge dos 7 HLLs: %s (erro %.2f%%)%n", fmt(exactWeek.size()),
                fmt(Math.round(week.estimate())), 100 * (week.estimate() - exactWeek.size()) / exactWeek.size());
        System.out.println("  » O máximo registrador a registrador é exatamente o HLL da união. Guardar um HLL por dia (12 KB)");
        System.out.println("    responde \"únicos em qualquer intervalo de dias\". Interseção não tem fórmula exata: só por inclusão-exclusão, com erro grande.");
    }

    /** Fluxo Zipf: o sketch acerta os frequentes e superestima os raros. */
    static void scenario5_cmsBasics() {
        title("Cenário 5 — Count-Min Sketch: 1 milhão de cliques em 100 mil produtos (Zipf), d = 5 × w = 2.000");
        Zipf zipf = new Zipf(100_000, 1.0, 5);
        CountMinSketch cms = new CountMinSketch(5, 2_000, false);
        Map<String, Long> exact = new HashMap<>();
        for (int i = 0; i < 1_000_000; i++) {
            String item = "produto-" + zipf.next();
            cms.add(item, 1);
            exact.merge(item, 1L, Long::sum);
        }
        System.out.printf("  sketch: %s (%d × %d contadores) · mapa exato: %s chaves distintas%n", bytes(cms.sizeInBytes()), cms.depth(), cms.width(), fmt(exact.size()));
        System.out.printf("  %-24s %10s %12s %10s%n", "produto", "real", "estimativa", "a mais");
        for (int rank : new int[]{0, 1, 9, 99, 999, 9_999, 50_000}) {
            String item = "produto-" + rank;
            long real = exact.getOrDefault(item, 0L), est = cms.estimate(item);
            System.out.printf("  %-24s %10s %12s %10s%n", item + " (#" + (rank + 1) + ")", fmt(real), fmt(est), "+" + fmt(est - real));
        }
        long under = exact.entrySet().stream().filter(e -> cms.estimate(e.getKey()) < e.getValue()).count();
        double bound = cms.epsilon() * cms.total();
        long within = exact.entrySet().stream().filter(e -> cms.estimate(e.getKey()) - e.getValue() <= bound).count();
        System.out.printf("  subestimativas: %d · dentro de ε·N = %.0f: %.2f%% dos produtos (garantia: 1 − δ = %.1f%%)%n",
                under, bound, 100.0 * within / exact.size(), 100 * (1 - Math.exp(-cms.depth())));
        System.out.println("  » O erro é absoluto (até ε·N), não relativo: +82 num produto com 83 mil cliques é nada; +240 num com 9 é tudo.");
        System.out.println("  » Por isso o Count-Min serve para achar os FREQUENTES, não para contar os raros.");
    }

    /** Largura, profundidade e conservative update. */
    static void scenario6_cmsSizing() {
        title("Cenário 6 — Dimensionando: erro médio a mais nos 100 mil produtos (mesmo fluxo)");
        Zipf zipf = new Zipf(100_000, 1.0, 5);
        List<String> stream = new ArrayList<>(1_000_000);
        for (int i = 0; i < 1_000_000; i++) stream.add("produto-" + zipf.next());
        Map<String, Long> exact = new HashMap<>();
        for (String s : stream) exact.merge(s, 1L, Long::sum);
        System.out.printf("  %-28s %10s %12s %14s %16s%n", "configuração", "memória", "ε·N", "erro médio", "erro no top-100");
        int[][] cfgs = {{5, 500}, {5, 2_000}, {5, 8_000}, {2, 2_000}, {10, 2_000}};
        for (int[] c : cfgs) {
            for (boolean cons : new boolean[]{false, true}) {
                if (cons && !(c[0] == 5 && c[1] == 2_000)) continue;
                CountMinSketch cms = new CountMinSketch(c[0], c[1], cons);
                for (String s : stream) cms.add(s, 1);
                double meanErr = exact.entrySet().stream().mapToLong(e -> cms.estimate(e.getKey()) - e.getValue()).average().orElse(0);
                double topErr = 0;
                for (int r = 0; r < 100; r++) {
                    String k = "produto-" + r;
                    topErr += (double) (cms.estimate(k) - exact.getOrDefault(k, 0L)) / exact.getOrDefault(k, 1L);
                }
                System.out.printf("  %-28s %10s %12.0f %14.1f %15.2f%%%n", "d=" + c[0] + " × w=" + fmt(c[1]) + (cons ? " conservative" : ""),
                        bytes(cms.sizeInBytes()), cms.epsilon() * cms.total(), meanErr, 100 * topErr / 100);
            }
        }
        System.out.println("  erro médio = quanto, em média, a estimativa passa do real; erro no top-100 = erro relativo médio dos 100 mais clicados");
        System.out.println("  » A largura manda no erro: 4x mais colunas, erro médio 5 a 7 vezes menor. A profundidade manda na CHANCE de errar muito.");
        System.out.println("  » Conservative update: mesma memória, bem menos erro. O preço: não dá mais para subtrair.");
    }

    /** Trending: top-10 de hashtags num fluxo, com um assunto que explode no meio. */
    static void scenario7_topK() {
        title("Cenário 7 — Trending: top-10 hashtags em 2 milhões de posts, com memória fixa");
        Zipf zipf = new Zipf(50_000, 1.0, 7);
        Random rnd = new Random(77);
        HeavyHitters hh = new HeavyHitters(10, new CountMinSketch(5, 2_000, true));
        Map<String, Long> exact = new HashMap<>();
        for (int i = 0; i < 2_000_000; i++) {
            String tag = i > 1_000_000 && rnd.nextDouble() < 0.03 ? "#final-da-copa" : "#tag" + zipf.next();
            hh.offer(tag);
            exact.merge(tag, 1L, Long::sum);
        }
        List<Map.Entry<String, Long>> real = new ArrayList<>(exact.entrySet());
        real.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        List<Map.Entry<String, Long>> approx = hh.top();
        Set<String> realTop = new HashSet<>();
        for (int i = 0; i < 10; i++) realTop.add(real.get(i).getKey());
        System.out.printf("  %-4s %-18s %10s   %-18s %10s%n", "#", "exato", "posts", "sketch + top-10", "estimativa");
        for (int i = 0; i < 10; i++) {
            System.out.printf("  %-4d %-18s %10s   %-18s %10s%s%n", i + 1, real.get(i).getKey(), fmt(real.get(i).getValue()),
                    approx.get(i).getKey(), fmt(approx.get(i).getValue()), realTop.contains(approx.get(i).getKey()) ? "" : "  ← fora do top real");
        }
        long hits = approx.stream().filter(e -> realTop.contains(e.getKey())).count();
        System.out.printf("  acertou %d de 10 · memória: sketch de %s + 10 candidatos · o exato guardou %s contadores%n",
                hits, bytes(new CountMinSketch(5, 2_000, true).sizeInBytes()), fmt(exact.size()));
        System.out.println("  » #final-da-copa apareceu só na segunda metade e entrou no topo: o top-k acompanha o fluxo ao vivo.");
        System.out.println("  » Num sistema real, usa-se uma janela (um sketch por minuto, somados ou com decaimento) para o \"trending\" esquecer o passado.");
    }

    // ---------- helpers ----------

    /** Amostrador Zipf por inversão da CDF: o item de posição r tem peso 1/(r+1)^s. */
    static final class Zipf {
        private final double[] cdf;
        private final Random rnd;

        Zipf(int n, double s, long seed) {
            cdf = new double[n];
            double sum = 0;
            for (int i = 0; i < n; i++) cdf[i] = sum += 1 / Math.pow(i + 1, s);
            for (int i = 0; i < n; i++) cdf[i] /= sum;
            rnd = new Random(seed);
        }

        int next() {
            double u = rnd.nextDouble();
            int lo = 0, hi = cdf.length - 1;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (cdf[mid] < u) lo = mid + 1; else hi = mid;
            }
            return lo;
        }
    }

    static String bytes(long b) {
        if (b >= 1024 * 1024) return String.format("%.1f MB", b / 1048576.0);
        if (b >= 1024) return String.format("%.1f KB", b / 1024.0);
        return b + " B";
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
