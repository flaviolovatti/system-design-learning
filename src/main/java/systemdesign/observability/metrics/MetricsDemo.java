package systemdesign.observability.metrics;

import static systemdesign.common.Console.title;

import systemdesign.storage.sketches.HyperLogLog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * Demo de um sistema de métricas e banco de séries temporais em 7 cenários.
 * Acompanhe a saída junto com docs/observability/55-metrics-timeseries.html.
 */
public class MetricsDemo {

    static final long SCRAPE_MS = 15_000;
    static final long T0 = 1_767_225_600_000L;   // 2026-01-01T00:00:00Z

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_aggregation();
        scenario2_gorilla();
        scenario3_blocksAndWal();
        scenario4_downsampling();
        scenario5_cardinality();
        scenario6_rateAndReset();
        scenario7_alerts();
    }

    // ---------------------------------------------------------------------------------------------

    /** Média de médias e média de p99s mentem; histogramas somados por faixa não. */
    static void scenario1_aggregation() {
        title("Cenário 1 — Agregar latência de 10 servidores: média, p99 e histograma");
        Random rnd = new Random(1);
        List<double[]> perServer = new ArrayList<>();
        List<Double> all = new ArrayList<>();
        Histogram merged = new Histogram(Histogram.LATENCY_MS);
        double sumOfMeans = 0, sumOfP99 = 0, maxP99 = 0;
        for (int s = 0; s < 10; s++) {
            boolean slow = s == 9;
            int n = slow ? 1_000 : 10_000;                       // o servidor lento recebe menos tráfego
            double median = slow ? 800 : 40;
            double[] v = new double[n];
            Histogram h = new Histogram(Histogram.LATENCY_MS);
            for (int i = 0; i < n; i++) {
                v[i] = median * Math.exp(0.6 * rnd.nextGaussian());   // lognormal
                h.observe(v[i]);
                all.add(v[i]);
            }
            merged = merged.merge(h);
            Arrays.sort(v);
            double mean = Arrays.stream(v).average().orElse(0), p99 = v[(int) (0.99 * n)];
            sumOfMeans += mean;
            sumOfP99 += p99;
            maxP99 = Math.max(maxP99, p99);
            perServer.add(new double[]{n, mean, p99});
        }
        double[] a = all.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double trueMean = Arrays.stream(a).average().orElse(0), trueP99 = a[(int) (0.99 * a.length)], trueP50 = a[a.length / 2];
        System.out.printf("  9 servidores com 10.000 requisições (mediana 40 ms) e 1 lento com 1.000 (mediana 800 ms)%n");
        System.out.printf("  servidor lento: média %.0f ms, p99 %.0f ms · um rápido: média %.0f ms, p99 %.0f ms%n",
                perServer.get(9)[1], perServer.get(9)[2], perServer.get(0)[1], perServer.get(0)[2]);
        System.out.printf("  %-40s %10s %10s%n", "", "média", "p99");
        System.out.printf("  %-40s %8.1f ms %8.0f ms%n", "verdade (todas as 91.000 requisições)", trueMean, trueP99);
        System.out.printf("  %-40s %8.1f ms %8.0f ms%n", "média das 10 médias / média dos 10 p99", sumOfMeans / 10, sumOfP99 / 10);
        System.out.printf("  %-40s %10s %8.0f ms%n", "maior p99 entre os servidores", "", maxP99);
        System.out.printf("  %-40s %8.1f ms %8.0f ms%n", "histogramas somados por faixa", merged.mean(), merged.quantile(0.99));
        System.out.printf("  p50 verdadeiro %.1f ms · p50 do histograma %.1f ms (faixa 25–50 ms)%n", trueP50, merged.quantile(0.5));
        System.out.printf("  custo: o histograma tem %d séries por servidor (%d faixas + _sum + _count), o p99 pronto teria 1%n",
                merged.series(), Histogram.LATENCY_MS.length + 1);
    }

    // ---------------------------------------------------------------------------------------------

    /** Compressão Gorilla em séries com formatos diferentes, com verificação de ida e volta. */
    static void scenario2_gorilla() {
        title("Cenário 2 — Compressão Gorilla: bytes por amostra (1 dia, scrape a cada 15 s = 5.760 amostras)");
        int n = 5_760;
        System.out.printf("  %-44s %12s %10s %12s%n", "série", "bytes/amostra", "× menor", "ida e volta");
        String[] names = {"up (sempre 1)", "requisições_total (counter inteiro)", "memória em bytes (gauge, varia devagar)",
                "temperatura com 1 casa decimal", "uso de CPU (double com ruído)", "counter, scrape com jitter de ±5 ms",
                "counter, 1% dos scrapes atrasa 2 s"};
        for (int kind = 0; kind < names.length; kind++) {
            Gorilla.Chunk c = new Gorilla.Chunk();
            List<double[]> raw = new ArrayList<>(n);
            Random rnd = new Random(2), clock = new Random(22);   // valores e relógio com sorteios independentes
            double counter = 0, mem = 512e6, temp = 22.0;
            for (int i = 0; i < n; i++) {
                long ts = T0 + i * SCRAPE_MS;
                if (kind == 5) ts += clock.nextInt(11) - 5;
                if (kind == 6 && clock.nextInt(100) == 0) ts += 2_000;
                counter += 140 + rnd.nextInt(21);
                if (rnd.nextInt(20) == 0) mem += 4096 * (rnd.nextInt(3) - 1);
                temp = Math.round((temp + 0.1 * (rnd.nextInt(3) - 1)) * 10) / 10.0;
                double v = switch (kind) {
                    case 0 -> 1;
                    case 1, 5, 6 -> counter;
                    case 2 -> mem;
                    case 3 -> temp;
                    default -> 0.35 + 0.05 * rnd.nextGaussian();
                };
                c.append(ts, v);
                raw.add(new double[]{ts, v});
            }
            List<double[]> back = c.decode();
            boolean ok = back.size() == raw.size();
            for (int i = 0; ok && i < raw.size(); i++) ok = back.get(i)[0] == raw.get(i)[0] && Double.compare(back.get(i)[1], raw.get(i)[1]) == 0;
            System.out.printf("  %-44s %12.2f %9.1fx %12s%n", names[kind], c.bytesPerSample(), 16 / c.bytesPerSample(), ok ? "idêntica" : "DIFERENTE");
            if (kind == 1) {
                System.out.printf("      timestamps: %s · valores: %s%n", cases(c.tsCases, new String[]{"dod=0", "7 bits", "9 bits", "12 bits", "32 bits"}),
                        cases(c.valCases, new String[]{"repetido", "mesma janela", "janela nova"}));
            }
            if (kind == 4) System.out.printf("      valores: %s%n", cases(c.valCases, new String[]{"repetido", "mesma janela", "janela nova"}));
            if (kind == 5 || kind == 6) System.out.printf("      timestamps: %s%n", cases(c.tsCases, new String[]{"dod=0", "7 bits", "9 bits", "12 bits", "32 bits"}));
        }
        System.out.println("  crua: 16 bytes por amostra (timestamp de 64 bits + double de 64 bits)");
        System.out.println("  » Timestamps regulares custam ~1 bit. O valor domina: inteiros e constantes comprimem muito; ruído em double, pouco.");
    }

    private static String cases(long[] c, String[] names) {
        long total = Arrays.stream(c).sum();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < c.length; i++) if (c[i] > 0) sb.append(String.format("%s %.1f%% ", names[i], 100.0 * c[i] / total));
        return sb.toString().trim();
    }

    // ---------------------------------------------------------------------------------------------

    /** Head em memória + WAL + blocos de 2 h; retenção e compactação por bloco inteiro. */
    static void scenario3_blocksAndWal() {
        title("Cenário 3 — Head, WAL e blocos imutáveis (200 séries, 3 dias, scrape de 15 s)");
        Tsdb db = new Tsdb();
        Random rnd = new Random(3);
        int seriesN = 200;
        double[] counters = new double[seriesN];
        long end = T0 + 3 * 24 * 3600_000L + 9_000_000L;   // 3 dias e 2,5 h
        for (long ts = T0; ts < end; ts += SCRAPE_MS) {
            for (int s = 0; s < seriesN; s++) {
                counters[s] += 100 + rnd.nextInt(50);
                db.append("http_requests_total{instance=\"srv-" + (s % 20) + "\",endpoint=\"/e" + (s / 20) + "\"}", ts, counters[s]);
            }
        }
        long samples = db.blocks.stream().mapToLong(Tsdb.Block::samples).sum();
        System.out.printf("  %d blocos de 2 h no disco, %s amostras, %s comprimidos (%.2f bytes/amostra)%n",
                db.blocks.size(), fmt(samples), mb(db.blockBytes()), (double) db.blockBytes() / samples);
        System.out.printf("  head na memória: %s amostras das últimas %.1f h · WAL desse trecho: %s (sem compressão)%n",
                fmt(db.headSamples()), (end - db.headStart()) / 3600_000.0, mb(db.walBytes));
        int replay = db.crashAndReplay();
        System.out.printf("  crash: o head some; na volta, o WAL reaplica %s amostras. Os %d blocos não são tocados (são imutáveis).%n",
                fmt(replay), db.blocks.size());
        long now = end;
        System.out.printf("  consulta da última 1 h abre %d bloco(s) · últimas 24 h, %d · 3 dias, %d%n",
                db.blocksTouched(now - 3600_000L, now), db.blocksTouched(now - 24 * 3600_000L, now), db.blocksTouched(T0, now));
        db.compact(24 * 3600_000L);
        System.out.printf("  depois de compactar em blocos de 1 dia: %d blocos; 3 dias abre %d%n",
                db.blocks.size(), db.blocksTouched(T0, now));
        int dropped = db.dropBefore(T0 + 24 * 3600_000L);
        System.out.printf("  retenção: apagar o primeiro dia é remover %d bloco inteiro, sem reescrever nada%n", dropped);
        System.out.println("  » Mesmo desenho da LSM tree (18): escrita sequencial no WAL, memória ordenada, arquivos imutáveis e compactação.");
    }

    // ---------------------------------------------------------------------------------------------

    /** Downsampling: a média de 5 min esconde o pico; min/max preservam. E quanto cada resolução custa. */
    static void scenario4_downsampling() {
        title("Cenário 4 — Downsampling e retenção: o pico de 45 s às 14:00");
        int n = 5_760;
        double[] cpu = new double[n];
        Random rnd = new Random(4);
        for (int i = 0; i < n; i++) cpu[i] = 30 + 3 * rnd.nextGaussian();
        int spike = 14 * 240;                                  // 14:00 (240 amostras por hora)
        for (int i = spike; i < spike + 3; i++) cpu[i] = 100;    // 3 scrapes = 45 s
        double rawMax = Arrays.stream(cpu).max().orElse(0);
        System.out.printf("  CPU: média ~30%%, um pico de 100%% por 45 s às 14:00 (máximo cru: %.0f%%)%n", rawMax);
        System.out.printf("  %-12s %16s %16s %16s%n", "resolução", "maior média", "maior máximo", "pontos por dia");
        for (int win : new int[]{1, 4, 20, 240}) {
            double maxAvg = 0, maxMax = 0;
            for (int i = 0; i < n; i += win) {
                double s = 0, m = 0;
                for (int j = i; j < i + win; j++) { s += cpu[j]; m = Math.max(m, cpu[j]); }
                maxAvg = Math.max(maxAvg, s / win);
                maxMax = Math.max(maxMax, m);
            }
            String label = win == 1 ? "15 s (cru)" : win == 4 ? "1 min" : win == 20 ? "5 min" : "1 h";
            System.out.printf("  %-12s %15.1f%% %15.1f%% %16s%n", label, maxAvg, maxMax, fmt(n / win));
        }
        Gorilla.Chunk c = new Gorilla.Chunk();
        for (int i = 0; i < n; i++) c.append(T0 + i * SCRAPE_MS, cpu[i]);
        double bps = c.bytesPerSample();
        double raw15d = 15 * 5_760 * bps, ds1y = 365 * 288 * 4 * bps, ds5y = 5 * 365 * 24 * 4 * bps;
        System.out.printf("  espaço por série (%.2f bytes/amostra medidos nesta série):%n", bps);
        System.out.printf("    cru por 15 dias: %s · 5 min por 1 ano (min, max, soma, contagem): %s · 1 h por 5 anos: %s%n",
                kb(raw15d), kb(ds1y), kb(ds5y));
        System.out.printf("    cru por 1 ano seria %s (%.1fx o de 5 min)%n", kb(365 * 5_760 * bps), (365 * 5_760 * bps) / ds1y);
        System.out.println("  » Guardar só a média do intervalo apaga picos. Por isso o downsampling guarda min, max, soma e contagem.");
    }

    // ---------------------------------------------------------------------------------------------

    /** Cardinalidade: cada combinação de labels é uma série. Um label com user_id explode tudo. */
    static void scenario5_cardinality() {
        title("Cenário 5 — Cardinalidade: cada combinação de valores de labels é uma série nova");
        String[] methods = {"GET", "POST", "PUT", "DELETE"};
        String[] statuses = {"200", "201", "400", "404", "500"};
        int endpoints = 50, instances = 20, users = 100_000, requests = 2_000_000;
        Random rnd = new Random(5);
        Set<String> base = new HashSet<>(), withUser = new HashSet<>();
        HyperLogLog hll = new HyperLogLog(14);
        long labelBytesBase = 0, labelBytesUser = 0;
        for (int i = 0; i < requests; i++) {
            String m = methods[rnd.nextInt(10) < 7 ? 0 : 1 + rnd.nextInt(3)];
            String st = statuses[rnd.nextInt(100) < 90 ? 0 : 1 + rnd.nextInt(4)];
            String key = "method=" + m + ",status=" + st + ",endpoint=/e" + rnd.nextInt(endpoints) + ",instance=srv-" + rnd.nextInt(instances);
            if (base.add(key)) labelBytesBase += key.length();
            int user = (int) Math.min(users - 1, Math.abs(rnd.nextGaussian()) * users / 2.5);
            String k2 = key + ",user_id=u" + user;
            if (withUser.add(k2)) labelBytesUser += k2.length();
            hll.add(k2);
        }
        int maxBase = methods.length * statuses.length * endpoints * instances;
        System.out.printf("  labels method(4) × status(5) × endpoint(50) × instance(20): até %s séries; %s requisições geraram %s%n",
                fmt(maxBase), fmt(requests), fmt(base.size()));
        System.out.printf("  + user_id (100 mil usuários): %s séries (%.0fx mais)%n", fmt(withUser.size()), (double) withUser.size() / base.size());
        System.out.printf("  só o texto dos labels: %s → %s; cada série ainda tem chunk, entradas no índice invertido e buffers no head%n",
                mb(labelBytesBase), mb(labelBytesUser));
        System.out.printf("  quantas séries? exato com um Set: %s · HyperLogLog de %s (exemplo 23): %s (erro %.2f%%)%n",
                fmt(withUser.size()), kb(hll.sizeInBytes()), fmt(Math.round(hll.estimate())), 100 * Math.abs(hll.estimate() - withUser.size()) / withUser.size());
        System.out.println("  » user_id, request_id, e-mail, URL completa: valores sem limite não vão em label. Vão em logs ou traces (exemplo 56).");
    }

    // ---------------------------------------------------------------------------------------------

    /** rate() precisa entender que um counter zera quando o processo reinicia. */
    static void scenario6_rateAndReset() {
        title("Cenário 6 — rate() de um counter que zera no restart (1 h, 100 req/s, restart aos 30 min)");
        int n = 240;
        double[] v = new double[n];
        double c = 5_000_000;   // já vinha contando desde antes
        for (int i = 0; i < n; i++) {
            if (i == 120) c = 0;                                // o processo reinicia: o counter volta a zero
            c += 100 * 15;
            v[i] = c;
        }
        double naive = (v[n - 1] - v[0]) / ((n - 1) * 15.0);
        double increase = 0;
        for (int i = 1; i < n; i++) increase += v[i] >= v[i - 1] ? v[i] - v[i - 1] : v[i];   // queda = reset: soma o valor novo inteiro
        double aware = increase / ((n - 1) * 15.0);
        System.out.printf("  primeiro valor %s, último %s%n", fmt((long) v[0]), fmt((long) v[n - 1]));
        System.out.printf("  (último − primeiro) / tempo: %.1f req/s   ← negativo, sem sentido%n", naive);
        System.out.printf("  somando os aumentos e tratando a queda como reset: %.1f req/s (verdade: 100,0)%n", aware);
        // três counters, um por status, em 3 instâncias que reiniciam em momentos diferentes
        Random rnd = new Random(6);
        String[] statuses = {"200", "404", "500"};
        double[] perSec = {88, 7, 5};
        Map<String, Double> byStatus = new TreeMap<>();
        double sumOfCountersRate = 0;
        double[] summed = new double[n];
        for (int s = 0; s < statuses.length; s++) {
            double total = 0;
            for (int inst = 0; inst < 3; inst++) {
                double[] cv = new double[n];
                double cc = 1_000_000 * (inst + 1);
                int restartAt = 40 + 70 * inst;
                for (int i = 0; i < n; i++) {
                    if (i == restartAt) cc = 0;
                    cc += perSec[s] / 3 * 15 * (0.8 + 0.4 * rnd.nextDouble());
                    cv[i] = cc;
                    summed[i] += cc;
                }
                total += resetAwareRate(cv);
            }
            byStatus.put(statuses[s], total);
        }
        sumOfCountersRate = resetAwareRate(summed);
        double all = byStatus.values().stream().mapToDouble(Double::doubleValue).sum();
        System.out.printf("  sum by (status) (rate(...)), 3 instâncias reiniciando em momentos diferentes: 200=%.1f/s 404=%.1f/s 500=%.1f/s → 5xx = %.1f%%%n",
                byStatus.get("200"), byStatus.get("404"), byStatus.get("500"), 100 * byStatus.get("500") / all);
        System.out.printf("  rate(sum(...)): somar os 9 counters antes e só depois calcular a taxa dá %.1f req/s (verdade: %.1f)%n", sumOfCountersRate, all);
        System.out.println("  » Por isso se faz rate() ANTES de somar: quando uma instância reinicia, a soma cai, a queda parece um reset do todo, e o total inteiro é contado de novo.");
    }

    static double resetAwareRate(double[] v) {
        double inc = 0;
        for (int i = 1; i < v.length; i++) inc += v[i] >= v[i - 1] ? v[i] - v[i - 1] : v[i];
        return inc / ((v.length - 1) * 15.0);
    }

    // ---------------------------------------------------------------------------------------------

    /** Alerta por limiar × alerta por burn rate do orçamento de erros de um SLO de 99,9%. */
    static void scenario7_alerts() {
        title("Cenário 7 — Alertas: limiar × burn rate (SLO de 99,9% em 30 dias, 1.000 req/min)");
        String[] incidents = {"pico de 3 min com 20% de erros", "queda de 20 min com 30% de erros", "lento: 0,8% de erros por 12 h", "ruído normal: 0,05% de erros"};
        System.out.printf("  %-36s %12s %12s %12s %12s %14s%n", "incidente (1 dia, por minuto)", "orçamento", "> 5% (5 min)", "> 1% (5 min)", "burn rápido", "burn lento");
        double[] spentPct = new double[incidents.length];
        for (int k = 0; k < incidents.length; k++) {
            double[] err = new double[1440];
            Arrays.fill(err, 0.0005);
            int start = 600, len = k == 0 ? 3 : k == 1 ? 20 : k == 2 ? 720 : 0;
            double rate = k == 0 ? 0.20 : k == 1 ? 0.30 : 0.008;
            for (int i = start; i < start + len; i++) err[i] = rate;
            double budget = 0.001 * 1000 * 1440 * 30;           // erros permitidos em 30 dias
            double spent = 0;
            for (double e : err) spent += e * 1000;
            String t5 = detect(err, start, i -> avg(err, i, 5) > 0.05);
            String t1 = detect(err, start, i -> avg(err, i, 5) > 0.01);
            // burn rate = taxa de erro / 0,1%. Rápido: 14,4x em 1 h E em 5 min. Lento: 6x em 6 h E em 30 min.
            String fast = detect(err, start, i -> avg(err, i, 60) / 0.001 > 14.4 && avg(err, i, 5) / 0.001 > 14.4);
            String slow = detect(err, start, i -> avg(err, i, 360) / 0.001 > 6 && avg(err, i, 30) / 0.001 > 6);
            spentPct[k] = 100 * spent / budget;
            System.out.printf("  %-36s %11.1f%% %12s %12s %12s %14s%n", incidents[k], spentPct[k], t5, t1, fast, slow);
        }
        System.out.println("  orçamento = parte dos erros permitidos no mês (43.200) gasta naquele dia");
        System.out.println("  células: minutos até o primeiro alerta, contados do início do incidente; \"—\" = não disparou");
        System.out.printf("  » O limiar acorda alguém pelo pico de 3 min (dia com %.1f%% do orçamento gasto, %.1f%% só de ruído) e não vê o vazamento lento (%.1f%%).%n",
                spentPct[0], spentPct[3], spentPct[2]);
        System.out.println("  » Burn rate pergunta \"neste ritmo, quando o orçamento acaba?\" e casa a urgência do alerta com o estrago.");
    }

    private interface MinuteRule {
        boolean fires(int minute);
    }

    private static String detect(double[] err, int start, MinuteRule rule) {
        for (int i = 0; i < err.length; i++) {
            if (rule.fires(i)) return i < start ? "falso" : String.valueOf(i - start + 1) + " min";
        }
        return "—";
    }

    private static double avg(double[] a, int end, int window) {
        int from = Math.max(0, end - window + 1);
        double s = 0;
        for (int i = from; i <= end; i++) s += a[i];
        return s / (end - from + 1);
    }

    // ---------------------------------------------------------------------------------------------

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String mb(double bytes) {
        return bytes >= 1024 * 1024 ? String.format("%.1f MB", bytes / 1048576) : String.format("%.1f KB", bytes / 1024);
    }

    static String kb(double bytes) {
        return bytes >= 1024 * 1024 ? String.format("%.1f MB", bytes / 1048576) : String.format("%.1f KB", bytes / 1024);
    }
}
