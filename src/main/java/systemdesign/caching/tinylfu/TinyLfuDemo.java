package systemdesign.caching.tinylfu;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.IntFunction;

/**
 * Exemplo 76: W-TinyLFU e políticas de admissão. Um cache bom não decide só quem sai (substituição);
 * decide também quem merece entrar (admissão). Compara LRU, LFU, 2Q, W-TinyLFU e o teto de Bélády em
 * traces sintéticos determinísticos.
 */
public final class TinyLfuDemo {

    private TinyLfuDemo() {
    }

    public static void main(String[] args) {
        decisoes();
        hitRatePorTamanho();
        scan();
        popularidadeMuda();
        oneHitWonders();
        janela();
        memoria();
        custo();
    }

    static double run(Policies.Cache c, long[] trace) {
        long hits = 0;
        for (long k : trace) if (c.access(k)) hits++;
        return (double) hits / trace.length;
    }

    static String pct(double x) {
        return String.format("%5.1f%%", 100 * x);
    }

    static List<IntFunction<Policies.Cache>> politicas() {
        return List.of(Policies.Lru::new, Policies.Lfu::new, Policies.TwoQ::new, WTinyLfu::standard, WTinyLfu::adaptive);
    }

    // 1 ----------------------------------------------------------------------------------------------
    static void decisoes() {
        title("1. A decisão de admissão, passo a passo (capacidade 5: janela 1 + principal 4, protected até 3)");
        WTinyLfu c = new WTinyLfu("W-TinyLFU", 5, 0.01, 4, true, false);
        c.log = new ArrayList<>();
        String seq = "AAABBBCCDDAEFGBHACFFFI";
        for (char ch : seq.toCharArray()) {
            long k = ch - 'A';
            c.log.clear();
            boolean hit = c.access(k);
            System.out.printf("%c %-6s %s%n", ch, hit ? "acerto" : "erro", c.contents());
            for (String l : c.log) System.out.println("         " + l);
        }
        System.out.printf("admitidas %d, rejeitadas %d%n", c.admitted, c.rejected);
    }

    // 2 ----------------------------------------------------------------------------------------------
    static void hitRatePorTamanho() {
        title("2. Hit rate × tamanho do cache em quatro traces (100 mil chaves, Zipf s=0.9)");
        long[][] ts = {Traces.zipf(100_000, 0.9, 1_000_000, 42), Traces.popularidadeMuda(100_000, 0.9, 200_000, 5, 11),
                Traces.oneHitWonders(100_000, 0.9, 1_000_000, 0.5, 5), Traces.rajadas(100_000, 0.9, 1_000_000, 13)};
        String[] names = {"Zipf estável (1 milhão de acessos)", "popularidade muda (5 fases de 200 mil)",
                "one-hit wonders (50% chaves únicas)", "rajadas (50% chaves novas repetidas logo em seguida)"};
        int[] caps = {100, 500, 1_000, 5_000, 10_000};
        for (int i = 0; i < ts.length; i++) {
            long[] t = ts[i];
            System.out.println();
            System.out.println(names[i]);
            System.out.printf("%-17s", "política");
            for (int cap : caps) System.out.printf("%9d", cap);
            System.out.println();
            for (IntFunction<Policies.Cache> f : politicas()) {
                System.out.printf("%-17s", f.apply(10).name());
                for (int cap : caps) System.out.printf("%9s", pct(run(f.apply(cap), t)));
                System.out.println();
            }
            System.out.printf("%-17s", "Bélády");
            for (int cap : caps) System.out.printf("%9s", pct(Policies.beladyHitRate(t, cap)));
            System.out.println();
        }
    }

    // 3 ----------------------------------------------------------------------------------------------
    static void scan() {
        int at = 400_000, len = 200_000, cap = 1_000;
        title("3. Resistência a scan: 200 mil chaves frias misturadas 1:1 ao Zipf a partir do acesso 400 mil (cap 1.000)");
        long[] t = Traces.scanMisturado(100_000, 0.9, 1_000_000, at, len, 7);
        int end = at + 2 * len;
        System.out.println("hit rate só dos acessos Zipf (os do scan nunca acertam)");
        System.out.printf("%-17s %12s %12s %16s %12s%n", "política", "antes", "durante", "10k após o fim", "total");
        for (IntFunction<Policies.Cache> f : politicas()) {
            Policies.Cache c = f.apply(cap);
            long[] h = new long[4], n = new long[4];
            for (int i = 0; i < t.length; i++) {
                boolean hit = c.access(t[i]);
                if (Traces.isScan(t[i])) continue;
                int seg = i < at ? 0 : i < end ? 1 : i < end + 10_000 ? 2 : -1;
                if (seg >= 0) { n[seg]++; if (hit) h[seg]++; }
                n[3]++; if (hit) h[3]++;
            }
            System.out.printf("%-17s %12s %12s %16s %12s%n", c.name(), pct((double) h[0] / n[0]),
                    pct((double) h[1] / n[1]), pct((double) h[2] / n[2]), pct((double) h[3] / n[3]));
        }
    }

    // 4 ----------------------------------------------------------------------------------------------
    static void popularidadeMuda() {
        int phases = 5, per = 200_000, cap = 1_000;
        title("4. Popularidade que muda: 5 fases de 200 mil acessos, ranking embaralhado a cada fase (cap 1.000)");
        long[] t = Traces.popularidadeMuda(100_000, 0.9, per, phases, 11);
        List<Policies.Cache> cs = List.of(new Policies.Lru(cap), new Policies.Lfu(cap),
                WTinyLfu.standard(cap), WTinyLfu.adaptive(cap), new WTinyLfu("W-TinyLFU sem aging", cap, 0.01, 1, false, true));
        System.out.printf("%-20s", "política");
        for (int p = 1; p <= phases; p++) System.out.printf("%9s", "fase " + p);
        System.out.printf("%9s%n", "total");
        for (Policies.Cache c : cs) {
            System.out.printf("%-20s", c.name());
            long all = 0;
            for (int p = 0; p < phases; p++) {
                long h = 0;
                for (int i = p * per; i < (p + 1) * per; i++) if (c.access(t[i])) h++;
                all += h;
                System.out.printf("%9s", pct((double) h / per));
            }
            System.out.printf("%9s", pct((double) all / t.length));
            if (c instanceof WTinyLfu w) System.out.printf("   (resets do sketch: %d)", w.sketch.resets);
            System.out.println();
        }
        System.out.printf("%-20s", "Bélády");
        System.out.printf("%54s%9s%n", "", pct(Policies.beladyHitRate(t, cap)));
    }

    // 5 ----------------------------------------------------------------------------------------------
    static void oneHitWonders() {
        int cap = 1_000;
        title("5. One-hit wonders: 50% dos acessos são chaves vistas uma única vez (cap 1.000)");
        long[] t = Traces.oneHitWonders(100_000, 0.9, 1_000_000, 0.5, 5);
        System.out.printf("%-38s %9s %10s %8s%n", "política", "hit rate", "memória", "resets");
        for (IntFunction<Policies.Cache> f : politicas()) {
            Policies.Cache c = f.apply(cap);
            System.out.printf("%-38s %9s%n", c.name(), pct(run(c, t)));
        }
        double[] factors = {0.25, 0.5, 1, 4};
        for (double fct : factors) {
            for (boolean dk : new boolean[]{false, true}) {
                String n = String.format("W-TinyLFU sketch %s×cap %s", fct < 1 ? String.valueOf(fct).replace('.', ',')
                        : String.valueOf((int) fct), dk ? "+ doorkeeper" : "");
                WTinyLfu c = new WTinyLfu(n, cap, 0.01, fct, true, dk);
                System.out.printf("%-38s %9s %8d B %8d%n", n, pct(run(c, t)), c.sketch.bytes(), c.sketch.resets);
            }
        }
        System.out.printf("%-38s %9s%n", "Bélády", pct(Policies.beladyHitRate(t, cap)));
        System.out.println("(doorkeeper = 1 bit por acesso da amostra de 10×cap; resets = vezes que o sketch envelheceu)");
    }

    // 6 ----------------------------------------------------------------------------------------------
    static void janela() {
        int cap = 1_000;
        title("6. Tamanho da janela LRU (cap 1.000): 0% é TinyLFU puro; 100% seria quase LRU");
        long[][] ts = {Traces.zipf(100_000, 0.9, 1_000_000, 42), Traces.scanMisturado(100_000, 0.9, 1_000_000, 400_000, 200_000, 7),
                Traces.popularidadeMuda(100_000, 0.9, 200_000, 5, 11), Traces.oneHitWonders(100_000, 0.9, 1_000_000, 0.5, 5),
                Traces.rajadas(100_000, 0.9, 1_000_000, 13)};
        String[] names = {"Zipf", "scan*", "muda", "one-hit", "rajadas"};
        double[] fr = {0, 0.01, 0.05, 0.2, 0.5};
        System.out.printf("%-10s", "janela");
        for (String n : names) System.out.printf("%10s", n);
        System.out.println();
        for (double f : fr) {
            System.out.printf("%-10s", (int) Math.round(f * 100) + "%");
            for (long[] t : ts) System.out.printf("%10s", pct(run(new WTinyLfu("w", cap, f, 1, true, true), t)));
            System.out.println();
        }
        System.out.printf("%-10s", "adapt.");
        StringBuilder fin = new StringBuilder();
        for (long[] t : ts) {
            WTinyLfu w = WTinyLfu.adaptive(cap);
            System.out.printf("%10s", pct(run(w, t)));
            fin.append(fin.length() > 0 ? ", " : "").append(w.windowCap() / 10.0).append('%');
        }
        System.out.println("   janela final: " + fin);
        System.out.printf("%-10s", "LRU");
        for (long[] t : ts) System.out.printf("%10s", pct(run(new Policies.Lru(cap), t)));
        System.out.println();
        System.out.println("* scan: hit rate de todos os acessos, inclusive os 200 mil do scan, que nunca acertam");
    }

    // 7 ----------------------------------------------------------------------------------------------
    static void memoria() {
        title("7. Memória do histórico de frequência (cap 10.000, Zipf 1 milhão de acessos)");
        int cap = 10_000;
        long[] t = Traces.zipf(100_000, 0.9, 1_000_000, 42);
        HashSet<Long> distinct = new HashSet<>();
        for (long k : t) distinct.add(k);
        WTinyLfu w = WTinyLfu.standard(cap);
        long sk = w.sketch.bytes();
        long exact = distinct.size() * 64L;    // HashMap<Long,Integer>: nó 32 B + Long 16 B + Integer 16 B
        System.out.printf("chaves distintas no trace: %,d%n", distinct.size());
        System.out.printf("sketch 4 bits × 4 linhas × %,d + doorkeeper: %,d bytes = %.1f B por item do cache%n",
                w.sketch.width, sk, (double) sk / cap);
        System.out.printf("mapa exato de contagens (~64 B por chave): %,d bytes = %.0f× o sketch%n", exact, (double) exact / sk);
    }

    // 8 ----------------------------------------------------------------------------------------------
    /**
     * Trabalho por acesso, contado e não medido: tempo em ns muda a cada execução e de máquina para máquina.
     * Aqui contam-se as operações que o W-TinyLFU acrescenta ao LRU: hashes do sketch e do doorkeeper,
     * comparações de admissão (candidata × vítima) e envelhecimentos.
     */
    static void custo() {
        title("8. Trabalho extra por acesso (cap 10.000, Zipf 1 milhão; contado, não medido)");
        long[] t = Traces.zipf(100_000, 0.9, 1_000_000, 42);
        System.out.printf("%-17s %8s %14s %14s %10s%n", "", "hit rate", "hashes/acesso", "admissões/ac.", "aging");
        for (IntFunction<Policies.Cache> f : politicas()) {
            Policies.Cache c = f.apply(10_000);
            double hr = run(c, t);
            if (c instanceof WTinyLfu w) {
                System.out.printf("%-17s %8s %14.2f %14.3f %10d%n", c.name(), pct(hr),
                        (double) w.sketch.hashes / t.length, (double) (w.admitted + w.rejected) / t.length, w.sketch.resets);
            } else {
                System.out.printf("%-17s %8s %14s %14s %10s%n", c.name(), pct(hr), "0", "-", "-");
            }
        }
        System.out.println("LRU, LFU e 2Q não têm sketch: o trabalho deles é o dos mapas e listas, que o W-TinyLFU também faz, mais o da tabela.");
    }
}
