package systemdesign.storage.cuckoo;

import static systemdesign.common.Console.title;

import java.util.List;
import java.util.Locale;

/**
 * Exemplo 89: cuckoo filter.
 *
 * Cenários:
 *  1. Passo a passo num filtro de 8 buckets × 2 slots: fingerprint, dois buckets, kicks, consulta e remoção.
 *  2. Até onde enche: ocupação na primeira falha por slots por bucket (b) e por maxKicks.
 *  3. Falso positivo × bits por item, cuckoo contra Bloom no mesmo orçamento.
 *  4. Remoção: o que ela devolve e os dois jeitos de estragar o filtro (remover o que não entrou, repetir demais).
 *  5. Acessos à memória por consulta: cuckoo × Bloom × Bloom em blocos.
 *  6. Crescer sem as chaves: filtro único, cascata e reconstrução.
 *  7. Comparação com os filtros estáticos e com contadores (fórmulas da literatura).
 */
public final class CuckooFilterDemo {

    static final String[] ANIMALS = {"gato", "cachorro", "peixe", "coelho", "papagaio", "cavalo", "vaca",
            "ovelha", "pato", "galinha", "porco", "cabra", "tartaruga", "burro", "pombo", "ganso", "peru"};
    static final String[] ABSENT = {"hamster", "lobo", "raposa", "urso", "tigre", "leão", "zebra", "girafa",
            "macaco", "camelo", "foca", "baleia", "golfinho", "coruja", "águia", "pinguim", "sapo", "cobra",
            "lagarto", "formiga", "abelha", "borboleta", "esquilo", "castor", "lontra", "texugo", "alce",
            "búfalo", "rinoceronte", "hipopótamo"};

    private CuckooFilterDemo() {
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        stepByStep();
        occupancy();
        falsePositives();
        deletion();
        memoryAccesses();
        growth();
        landscape();
    }

    // ------------------------------------------------------------------ 1
    static void stepByStep() {
        title("1. Passo a passo: 8 buckets × 2 slots, fingerprint de 8 bits");
        CuckooFilter cf = new CuckooFilter(8, 2, 8, 500, 89);
        System.out.println("chave        fp   i1  i2  resultado");
        for (String a : ANIMALS) {
            List<CuckooFilter.Move> t = cf.startTrace();
            int fp = cf.fp(a), i1 = cf.i1(a), i2 = cf.i2(a);
            CuckooFilter.Result r = cf.insert(a);
            boolean ok = r == CuckooFilter.Result.OK;
            String where;
            if (!ok) where = String.format("%d kicks sem lugar: entrou, o último expulso (%02x) foi para a reserva", t.size(), cf.victimFp);
            else if (t.isEmpty()) where = "bucket " + (contains(cf, i1, fp) ? i1 : i2);
            else where = t.size() + " kick(s): " + path(t);
            System.out.printf("%-12s %02x  %2d  %2d  %s%n", a, fp, i1, i2, where);
            if (!ok) break;
        }
        cf.trace = null;
        System.out.printf("%n%d fingerprints: %d slots cheios + %d na reserva. Filtro cheio: novas inserções são recusadas.%n",
                cf.count, cf.count - (cf.victimUsed ? 1 : 0), cf.victimUsed ? 1 : 0);
        printTable(cf);

        String sym = "burro";
        int fp = cf.fp(sym), a = cf.i1(sym), b = CuckooHash.alt(a, fp, cf.m);
        System.out.printf("%nsimetria do XOR (%s, fp %02x): alt(%d) = %d e alt(%d) = %d%n", sym, fp, a, b, b, CuckooHash.alt(b, fp, cf.m));
        System.out.println("  o bucket alternativo sai só do bucket atual e do fingerprint: dá para mover sem a chave.");

        System.out.println("\nconsultas (lê no máximo 2 buckets):");
        for (String q : new String[]{"gato", "pombo"}) {
            long r0 = cf.bucketReads;
            boolean in = cf.contains(q);
            System.out.printf("  %-10s fp %02x buckets %d/%d → %s (%d bucket(s) lido(s))%n", q, cf.fp(q), cf.i1(q), cf.i2(q),
                    in ? "TALVEZ → está mesmo" : "NÃO", cf.bucketReads - r0);
        }
        int tested = 0;
        for (int n = 0; ; n++) {
            String q = n < ABSENT.length ? ABSENT[n] : "bicho-" + (n - ABSENT.length + 1);
            tested++;
            long r0 = cf.bucketReads;
            boolean in = cf.contains(q);
            if (in || tested <= 2) {
                System.out.printf("  %-10s fp %02x buckets %d/%d → %s (%d bucket(s) lido(s))%n", q, cf.fp(q), cf.i1(q), cf.i2(q),
                        in ? "TALVEZ → FALSO POSITIVO" : "NÃO está (certeza)", cf.bucketReads - r0);
            }
            if (in) {
                for (String x : ANIMALS) {
                    if (cf.fp(x) == cf.fp(q) && (cf.i1(x) == cf.i1(q) || cf.i1(x) == cf.i2(q)))
                        System.out.printf("  mesmo fingerprint %02x e mesmo par de buckets que %s%n", cf.fp(q), x);
                }
                System.out.printf("  %d ausentes testados até achar um. Teoria com o filtro cheio: até 2b/2^f = %s por consulta.%n",
                        tested, pct(2.0 * cf.b / 256, 2));
                break;
            }
        }

        System.out.println("\nremoção:");
        for (String d : new String[]{"peixe"}) {
            boolean was = cf.victimUsed;
            boolean ok = cf.delete(d);
            System.out.printf("  delete %s → %s%s%n", d, ok ? "removido" : "não achado",
                    was && !cf.victimUsed ? String.format("; a reserva voltou para a tabela (%d de %d slots, sem reserva)", cf.count, cf.slots()) : "");
            System.out.printf("  contains %s → %s%n", d, cf.contains(d) ? "TALVEZ" : "NÃO");
        }
        printTable(cf);
        CuckooFilter.Result r = cf.insert("hamster");
        System.out.printf("  insert hamster → %s%n", r == CuckooFilter.Result.OK ? "ok"
                : r == CuckooFilter.Result.STASHED ? String.format("%d kicks sem lugar: entrou, %02x foi para a reserva e o filtro encheu de novo", cf.maxKicks, cf.victimFp) : "recusado");
        System.out.printf("  insert lobo    → %s%n", cf.insert("lobo") == CuckooFilter.Result.FULL ? "recusado: filtro cheio (reserva ocupada)" : "ok");
    }

    // ------------------------------------------------------------------ 2
    record Fill(double load, double kicksPerInsert) {
    }

    /** Insere chaves novas até a primeira inserção estourar maxKicks; devolve a ocupação antes dela. */
    static Fill fillUntilFailure(int slots, int b, int maxKicks, int trial) {
        CuckooFilter cf = new CuckooFilter(slots / b, b, 16, maxKicks, 8900 + trial);
        for (int i = 0; ; i++) {
            if (cf.insert("t" + trial + "-" + i) != CuckooFilter.Result.OK) {
                return new Fill((double) (cf.count - 1) / slots, (double) cf.kicks / (i + 1));
            }
        }
    }

    static void occupancy() {
        title("2. Até onde enche: ocupação na primeira falha");
        int slots = 1 << 16, trials = 5;
        System.out.printf("%,d slots, fingerprint de 16 bits, maxKicks = 500, %d tabelas com chaves e sementes diferentes%n%n", slots, trials);
        System.out.println("b (slots/bucket)   ocupação na 1ª falha (média · mín–máx)   kicks por inserção até lá");
        for (int b : new int[]{1, 2, 4, 8}) {
            double sum = 0, min = 1, max = 0, kick = 0;
            for (int t = 0; t < trials; t++) {
                Fill fl = fillUntilFailure(slots, b, 500, t);
                sum += fl.load(); min = Math.min(min, fl.load()); max = Math.max(max, fl.load()); kick += fl.kicksPerInsert();
            }
            System.out.printf("b = %d              %s · %s–%s                        %.2f%n", b, pct(sum / trials, 1), pct(min, 1), pct(max, 1), kick / trials);
        }

        System.out.println("\nb = 4, variando maxKicks:");
        System.out.println("maxKicks   ocupação na 1ª falha (média)   kicks por inserção");
        for (int mk : new int[]{0, 10, 50, 100, 500, 2000}) {
            double sum = 0, kick = 0;
            for (int t = 0; t < trials; t++) {
                Fill fl = fillUntilFailure(slots, 4, mk, t);
                sum += fl.load(); kick += fl.kicksPerInsert();
            }
            System.out.printf("%8d   %s                          %.2f%n", mk, pct(sum / trials, 1), kick / trials);
        }

        System.out.println("\nb = 4, maxKicks = 500: o custo de inserir cresce perto do fim (média das 5 tabelas)");
        double[] edges = {0, 0.5, 0.8, 0.9, 0.95, 1.01};
        long[] kicksBand = new long[edges.length - 1], insBand = new long[edges.length - 1], maxBand = new long[edges.length - 1];
        for (int t = 0; t < trials; t++) {
            CuckooFilter cf = new CuckooFilter(slots / 4, 4, 16, 500, 8900 + t);
            for (int i = 0; ; i++) {
                double load = cf.load();
                int band = 0;
                while (load >= edges[band + 1]) band++;
                long k0 = cf.kicks;
                CuckooFilter.Result r = cf.insert("t" + t + "-" + i);
                if (r != CuckooFilter.Result.OK) break;
                kicksBand[band] += cf.kicks - k0; insBand[band]++;
                maxBand[band] = Math.max(maxBand[band], cf.kicks - k0);
            }
        }
        System.out.println("faixa de ocupação   kicks por inserção   pior inserção");
        String[] names = {"0–50%", "50–80%", "80–90%", "90–95%", "95%–falha"};
        for (int i = 0; i < names.length; i++) {
            if (insBand[i] == 0) continue;
            System.out.printf("%-18s  %8.2f            %5d%n", names[i], (double) kicksBand[i] / insBand[i], maxBand[i]);
        }
    }

    // ------------------------------------------------------------------ 3
    static final int QUERIES = 1_000_000;

    static double fprCuckoo(CuckooFilter cf) {
        int hits = 0;
        for (int i = 0; i < QUERIES; i++) if (cf.contains("q-" + i)) hits++;
        return (double) hits / QUERIES;
    }

    static double fprBloom(BloomModels.Bloom bf) {
        int hits = 0;
        for (int i = 0; i < QUERIES; i++) if (bf.contains("q-" + i)) hits++;
        return (double) hits / QUERIES;
    }

    static double fprBlocked(BloomModels.Blocked bf) {
        int hits = 0;
        for (int i = 0; i < QUERIES; i++) if (bf.contains("q-" + i)) hits++;
        return (double) hits / QUERIES;
    }

    static int optimalK(double bitsPerItem) {
        return Math.max(1, (int) Math.round(Math.log(2) * bitsPerItem));
    }

    static void falsePositives() {
        title("3. Falso positivo × bits por item: cuckoo contra Bloom");
        int m = 1 << 16, b = 4, slots = m * b, n = (int) Math.round(0.95 * slots);
        System.out.printf("cuckoo: %,d buckets × %d slots, %,d chaves (95%% de ocupação); Bloom com os mesmos bits por item e k ótimo;%n", m, b, n);
        System.out.printf("%,d consultas a chaves ausentes por linha%n%n", QUERIES);
        System.out.println("f    bits/item   cuckoo medido   teoria 2bα/2^f   Bloom k   Bloom medido   quem ganha");
        for (int f : new int[]{4, 6, 8, 10, 12, 14, 16}) {
            CuckooFilter cf = new CuckooFilter(m, b, f, 500, 89);
            for (int i = 0; i < n; i++) cf.insert("k-" + i);
            double bpi = (double) cf.memoryBits() / n;
            double fc = fprCuckoo(cf), theory = 1 - Math.pow(1 - 1.0 / (1 << f), 2.0 * b * 0.95);
            int k = optimalK(bpi);
            BloomModels.Bloom bf = new BloomModels.Bloom(cf.memoryBits(), k);
            for (int i = 0; i < n; i++) bf.add("k-" + i);
            double fb = fprBloom(bf);
            System.out.printf("%-4d %6.2f      %-13s   %-14s   %4d      %-12s   %s%n", f, bpi, pctAuto(fc), pctAuto(theory), k, pctAuto(fb),
                    fc < fb ? "cuckoo" : "Bloom");
        }

        System.out.println("\nbits por item para chegar num alvo de falso positivo (fórmulas, b = 4, α = 95%):");
        System.out.println("alvo ε    Bloom 1,44·log2(1/ε)   cuckoo f inteiro   cuckoo semi-sort (−1 bit)   o menor");
        for (double e : new double[]{0.10, 0.03, 0.01, 0.003, 0.001, 0.0001}) {
            double bloom = 1.44 * log2(1 / e);
            int f = (int) Math.ceil(log2(2.0 * b / e));
            double ck = f / 0.95, semi = (f - 1) / 0.95;
            String best = bloom <= semi ? "Bloom" : (ck <= bloom ? "cuckoo (os dois)" : "cuckoo semi-sort");
            System.out.printf("%-8s  %6.2f                 %6.2f (f=%d)       %6.2f                      %s%n", pctAuto(e), bloom, ck, f, semi, best);
        }
        System.out.printf("ponto de virada (f contínuo): cuckoo ganha abaixo de ε ≈ %s; com semi-sort, abaixo de ε ≈ %s%n",
                pctAuto(crossover(3)), pctAuto(crossover(2)));
    }

    /** Maior ε em que (log2(1/ε) + c) / 0,95 ≤ 1,44·log2(1/ε). */
    static double crossover(double c) {
        double x = c / (1.44 * 0.95 - 1);   // log2(1/ε) em que as duas retas se cruzam
        return Math.pow(2, -x);
    }

    static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    /** Percentual com casas suficientes para valores pequenos. */
    static String pctAuto(double x) {
        double p = x * 100;
        if (p >= 10) return String.format("%.1f%%", p);
        if (p >= 1) return String.format("%.2f%%", p);
        if (p >= 0.1) return String.format("%.3f%%", p);
        return String.format("%.4f%%", p);
    }

    // ------------------------------------------------------------------ 4
    static void deletion() {
        title("4. Remoção: o que ela devolve e como estragar o filtro");
        int m = 1 << 14, b = 4, f = 12, n = 60_000, half = 30_000;
        CuckooFilter cf = new CuckooFilter(m, b, f, 500, 89);
        for (int i = 0; i < n; i++) cf.insert("k-" + i);
        double before = fprCuckoo(cf);
        double bpi = (double) cf.memoryBits() / n;
        System.out.printf("cuckoo %,d × %d, f = %d: %,d chaves (%s), %.2f bits por chave, falso positivo %s%n",
                m, b, f, n, pct(cf.load(), 1), bpi, pctAuto(before));

        int removed = 0;
        for (int i = 0; i < half; i++) if (cf.delete("k-" + i)) removed++;
        int fn = 0;
        for (int i = half; i < n; i++) if (!cf.contains("k-" + i)) fn++;
        double after = fprCuckoo(cf);
        System.out.printf("remove as %,d primeiras: %,d removidas, ocupação %s, falso positivo %s, falsos negativos nas %,d que ficaram: %d%n",
                half, removed, pct(cf.load(), 1), pctAuto(after), n - half, fn);

        BloomModels.Bloom stale = new BloomModels.Bloom(cf.memoryBits(), optimalK(bpi));
        for (int i = 0; i < n; i++) stale.add("k-" + i);
        BloomModels.Bloom fresh = new BloomModels.Bloom(cf.memoryBits(), optimalK((double) cf.memoryBits() / half));
        for (int i = half; i < n; i++) fresh.add("k-" + i);
        System.out.printf("Bloom na mesma memória: não remove, continua com as %,d e falso positivo %s; reconstruído só com as %,d: %s%n",
                n, pctAuto(fprBloom(stale)), n - half, pctAuto(fprBloom(fresh)));
        double bloomBits = 1.44 * log2(1 / before);
        System.out.printf("para remover num Bloom, contadores de 4 bits: %.2f × 4 = %.2f bits por chave no ε de %s (cuckoo: %.2f)%n",
                bloomBits, bloomBits * 4, pctAuto(before), bpi);

        // contagem aproximada
        int over = 0;
        for (int i = half; i < n; i++) if (cf.count("k-" + i) > 1) over++;
        for (int r = 0; r < 3; r++) cf.insert("repetida");
        System.out.printf("%ncount(\"repetida\") depois de 3 inserções: %d; chaves inseridas 1 vez com count > 1 por colisão: %d de %,d%n",
                cf.count("repetida"), over, n - half);
        for (int r = 0; r < 3; r++) cf.delete("repetida");

        // remover o que nunca entrou
        int tries = 200_000, wrong = 0;
        for (int i = 0; i < tries; i++) if (cf.delete("nunca-" + i)) wrong++;
        int fn2 = 0;
        for (int i = half; i < n; i++) if (!cf.contains("k-" + i)) fn2++;
        System.out.printf("%nremover %,d chaves que nunca entraram: %,d remoções \"deram certo\" (fingerprint igual no mesmo par de buckets)%n", tries, wrong);
        System.out.printf("  falsos negativos nas %,d chaves que estão no conjunto: %d → o filtro passou a dizer NÃO para quem está%n", n - half, fn2);

        // repetir demais a mesma chave
        CuckooFilter dup = new CuckooFilter(m, b, f, 500, 89);
        int ok = 0;
        CuckooFilter.Result r;
        while ((r = dup.insert("popular")) == CuckooFilter.Result.OK) ok++;
        System.out.printf("%nfiltro novo, inserindo \"popular\" sem parar: %d cópias entram (2b = %d), a %dª estoura %d kicks (%s)%n",
                ok, 2 * b, ok + 1, dup.maxKicks, r);
        System.out.printf("  ocupação %s e o filtro já recusa qualquer chave: insert \"outra\" → %s%n", pctAuto(dup.load()), dup.insert("outra"));
        CuckooFilter guard = new CuckooFilter(m, b, f, 500, 89);
        int kept = 0;
        for (int i = 0; i < 100; i++) if (guard.contains("popular") || guard.insert("popular") == CuckooFilter.Result.OK) kept = guard.count("popular");
        System.out.printf("  com \"insere só se contains der NÃO\": 100 tentativas, count = %d, filtro segue aceitando (insert \"outra\" → %s)%n",
                kept, guard.insert("outra"));
    }

    // ------------------------------------------------------------------ 5
    /** Linhas de cache de 64 bytes que um bucket de b·f bits ocupa, com os buckets empacotados em sequência. */
    static int lines(CuckooFilter cf, int bucket) {
        long bits = (long) cf.b * cf.f, start = bucket * bits, end = start + bits - 1;
        return (int) (end / 512 - start / 512 + 1);
    }

    static void memoryAccesses() {
        title("5. Acessos à memória por consulta");
        int m = 1 << 16, b = 4, f = 12, n = (int) Math.round(0.95 * m * b);
        CuckooFilter cf = new CuckooFilter(m, b, f, 500, 89);
        for (int i = 0; i < n; i++) cf.insert("k-" + i);
        long bits = cf.memoryBits();
        double bpi = (double) bits / n;
        int k = optimalK(bpi);
        BloomModels.Bloom bf = new BloomModels.Bloom(bits, k);
        BloomModels.Blocked bl = new BloomModels.Blocked(bits, k);
        for (int i = 0; i < n; i++) { bf.add("k-" + i); bl.add("k-" + i); }
        System.out.printf("%,d chaves, %.2f bits por chave nas três estruturas; linha de cache = 64 bytes; buckets de %d bits empacotados%n%n", n, bpi, b * f);

        long posLines = 0, posBuckets = 0, negLines = 0, negBuckets = 0;
        int sample = 200_000;
        for (int i = 0; i < sample; i++) {
            String key = "k-" + i;
            int fp = cf.fp(key), i1 = cf.i1(key), i2 = cf.i2(key);
            posBuckets++; posLines += lines(cf, i1);
            if (!contains(cf, i1, fp) && i2 != i1) { posBuckets++; posLines += lines(cf, i2); }
        }
        for (int i = 0; i < QUERIES; i++) {
            String key = "q-" + i;
            int i1 = cf.i1(key), i2 = cf.i2(key);
            negBuckets++; negLines += lines(cf, i1);
            if (i2 != i1) { negBuckets++; negLines += lines(cf, i2); }
        }
        double fc = fprCuckoo(cf);

        bf.lineReads = 0;
        for (int i = 0; i < sample; i++) bf.contains("k-" + i);
        double bPos = (double) bf.lineReads / sample;
        bf.lineReads = 0;
        double fb = fprBloom(bf);
        double bNeg = (double) bf.lineReads / QUERIES;
        double fbl = fprBlocked(bl);

        System.out.println("estrutura                  falso positivo   linhas lidas (presente)   linhas lidas (ausente)");
        System.out.printf("cuckoo b=4, f=12           %-14s   %4.2f (%4.2f buckets)       %4.2f (%4.2f buckets)%n",
                pctAuto(fc), (double) posLines / sample, (double) posBuckets / sample, (double) negLines / QUERIES, (double) negBuckets / QUERIES);
        System.out.printf("Bloom k=%-2d                 %-14s   %4.2f                      %4.2f (para no 1º bit zero)%n", k, pctAuto(fb), bPos, bNeg);
        System.out.printf("Bloom em blocos de 512 bits %-14s  1,00                      1,00%n", pctAuto(fbl));
        System.out.printf("%ncuckoo: chave presente resolvida no 1º bucket em %s das consultas; ausente sempre lê os 2.%n", pct(2 - (double) posBuckets / sample, 0));
        System.out.printf("Bloom padrão: presente lê as %d linhas (acessos aleatórios); ausente para no primeiro bit zero.%n", k);
        System.out.println("Bloom em blocos: 1 linha sempre, pagando falso positivo maior pelos bits concentrados no bloco.");
    }

    // ------------------------------------------------------------------ 6
    /** Filtros em cascata: quando o atual enche, abre outro com o dobro de buckets (e opcionalmente +1 bit). */
    static final class Cascade {
        final java.util.ArrayList<CuckooFilter> filters = new java.util.ArrayList<>();
        final boolean tighten;
        long inserts;

        Cascade(int m0, int f0, boolean tighten) {
            this.tighten = tighten;
            filters.add(new CuckooFilter(m0, 4, f0, 500, 89));
        }

        void insert(String key) {
            inserts++;
            CuckooFilter cur = filters.get(filters.size() - 1);
            if (cur.insert(key) == CuckooFilter.Result.FULL) {
                CuckooFilter next = new CuckooFilter(cur.m * 2, 4, tighten ? cur.f + 1 : cur.f, 500, 89 + filters.size());
                filters.add(next);
                next.insert(key);
            }
        }

        boolean contains(String key) {
            for (CuckooFilter c : filters) if (c.contains(key)) return true;
            return false;
        }

        long bits() {
            long t = 0;
            for (CuckooFilter c : filters) t += c.memoryBits();
            return t;
        }
    }

    static void growth() {
        title("6. Crescer sem as chaves: filtro único, cascata e reconstrução");
        int n = 100_000, m0 = 1 << 10, f0 = 12;
        System.out.printf("começa com %,d buckets × 4 (%,d slots), f = %d; chegam %,d chaves sem aviso do total%n%n", m0, m0 * 4, f0, n);
        System.out.println("estratégia                              filtros   bits/chave   falso positivo   buckets lidos (ausente)   inserções feitas");

        CuckooFilter known = new CuckooFilter(1 << 15, 4, f0, 500, 89);
        for (int i = 0; i < n; i++) known.insert("k-" + i);
        int hits = 0;
        for (int i = 0; i < QUERIES; i++) if (known.contains("q-" + i)) hits++;
        System.out.printf("%-38s  %7d   %10.2f   %-14s   %23.2f   %,16d%n", "sabendo o total (32.768 buckets, " + pct(known.load(), 0) + ")",
                1, (double) known.memoryBits() / n, pctAuto((double) hits / QUERIES), 2.0, n);

        for (boolean tighten : new boolean[]{false, true}) {
            Cascade c = new Cascade(m0, f0, tighten);
            for (int i = 0; i < n; i++) c.insert("k-" + i);
            hits = 0;
            for (int i = 0; i < QUERIES; i++) if (c.contains("q-" + i)) hits++;
            String name = tighten ? "cascata, dobra e +1 bit por nível" : "cascata, dobra e mantém f";
            StringBuilder fs = new StringBuilder();
            for (CuckooFilter x : c.filters) fs.append(fs.length() == 0 ? "" : ",").append(x.f);
            System.out.printf("%-38s  %7d   %10.2f   %-14s   %23.2f   %,16d   f = %s%n", name, c.filters.size(), (double) c.bits() / n,
                    pctAuto((double) hits / QUERIES), 2.0 * c.filters.size(), c.inserts, fs);
        }

        // reconstrução: guarda as chaves na fonte e reinsere tudo num filtro com o dobro de buckets
        int m = m0;
        long inserts = 0;
        CuckooFilter cur = new CuckooFilter(m, 4, f0, 500, 89);
        int rebuilds = 0;
        for (int i = 0; i < n; i++) {
            inserts++;
            if (cur.insert("k-" + i) != CuckooFilter.Result.OK) {
                m *= 2;
                rebuilds++;
                cur = new CuckooFilter(m, 4, f0, 500, 89);
                for (int j = 0; j <= i; j++) { cur.insert("k-" + j); inserts++; }
            }
        }
        hits = 0;
        for (int i = 0; i < QUERIES; i++) if (cur.contains("q-" + i)) hits++;
        System.out.printf("%-38s  %7d   %10.2f   %-14s   %23.2f   %,16d   %d reconstruções, final %s cheio%n", "reconstrói a partir da fonte",
                1, (double) cur.memoryBits() / n, pctAuto((double) hits / QUERIES), 2.0, inserts, rebuilds, pct(cur.load(), 0));
    }

    // ------------------------------------------------------------------ 7
    static void landscape() {
        title("7. Onde o cuckoo fica entre os filtros (fórmulas da literatura)");
        System.out.println("bits por chave para cada alvo; premissas: Bloom 1,44·log2(1/ε); contadores de 4 bits; cuckoo b=4 a 95%;");
        System.out.println("quotient filter com r = ⌈log2(1/ε)⌉ + 3 bits por slot a 75%; XOR 1,23·⌈log2(1/ε)⌉; binary fuse 1,125·⌈log2(1/ε)⌉\n");
        double[] eps = {0.01, 0.001, 0.0001};
        System.out.println("filtro                 ε=1%     ε=0,1%   ε=0,01%   insere depois   remove   acessos por consulta");
        row("limite teórico", eps, e -> log2(1 / e), "—", "—", "—");
        row("Bloom", eps, e -> 1.44 * log2(1 / e), "sim", "não", "k aleatórios");
        row("Bloom com contadores", eps, e -> 4 * 1.44 * log2(1 / e), "sim", "sim", "k aleatórios");
        row("cuckoo", eps, e -> Math.ceil(log2(8 / e)) / 0.95, "sim, até encher", "sim", "até 2");
        row("cuckoo semi-sort", eps, e -> (Math.ceil(log2(8 / e)) - 1) / 0.95, "sim, até encher", "sim", "até 2");
        row("quotient filter", eps, e -> (Math.ceil(log2(1 / e)) + 3) / 0.75, "sim, até encher", "sim", "1 região contígua");
        row("XOR filter", eps, e -> 1.23 * Math.ceil(log2(1 / e)), "não (estático)", "não", "3");
        row("binary fuse", eps, e -> 1.125 * Math.ceil(log2(1 / e)), "não (estático)", "não", "3");
    }

    static void row(String name, double[] eps, java.util.function.DoubleUnaryOperator bits, String ins, String del, String acc) {
        StringBuilder sb = new StringBuilder(String.format("%-22s", name));
        for (double e : eps) sb.append(String.format(" %6.2f  ", bits.applyAsDouble(e)));
        sb.append(String.format(" %-15s %-8s %s", ins, del, acc));
        System.out.println(sb);
    }

    static boolean contains(CuckooFilter cf, int bucket, int fp) {
        for (int s = 0; s < cf.b; s++) if (cf.at(bucket, s) == fp) return true;
        return false;
    }

    static String path(List<CuckooFilter.Move> t) {
        StringBuilder sb = new StringBuilder();
        for (CuckooFilter.Move mv : t) sb.append(String.format("%02x %d→%d  ", mv.fp(), mv.from(), mv.to()));
        return sb.toString().trim();
    }

    static void printTable(CuckooFilter cf) {
        for (int i = 0; i < cf.m; i++) {
            StringBuilder sb = new StringBuilder(String.format("  bucket %d:", i));
            for (int s = 0; s < cf.b; s++) {
                int v = cf.at(i, s);
                sb.append(v == 0 ? "  --" : String.format("  %02x", v));
            }
            System.out.println(sb);
        }
        if (cf.victimUsed) System.out.printf("  reserva: %02x (bucket %d)%n", cf.victimFp, cf.victimIndex);
    }

    static String pct(double x, int d) {
        return String.format("%." + d + "f%%", x * 100);
    }
}
