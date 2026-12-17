package systemdesign.storage.aries;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * Modelos dos cenários 5 a 8: group commit, página rasgada, granularidade do log e arquivamento.
 * Cada um declara suas premissas de custo; os números saem daqui, não de um disco real.
 */
final class Models {

    private Models() {
    }

    // ------------------------------------------------------------------ 5
    static final double FSYNC_MS = 1.0;

    static double[] arrivals(double perSec, int n, long seed) {
        Random rnd = new Random(seed);
        double[] a = new double[n];
        double t = 0;
        for (int i = 0; i < n; i++) {
            t += -Math.log(1 - rnd.nextDouble()) * 1000.0 / perSec;
            a[i] = t;
        }
        return a;
    }

    /** Resultado: fsyncs/s, commits por fsync, p50, p99 (ms), vazão (commits/s), commits perdidos num crash (pior caso). */
    static double[] simulate(double[] a, int mode, double delayMs) {
        int n = a.length;
        double[] done = new double[n];
        long fsyncs = 0;
        long lostWorst = 0;
        switch (mode) {
            case 0 -> { // um fsync por commit, em fila
                double free = 0;
                for (int i = 0; i < n; i++) {
                    double start = Math.max(a[i], free);
                    free = start + FSYNC_MS;
                    done[i] = free;
                    fsyncs++;
                }
            }
            case 1 -> { // group commit: quando o disco libera, um fsync leva todos os que chegaram
                double free = 0;
                int i = 0;
                while (i < n) {
                    double start = Math.max(a[i], free);
                    if (a[i] >= free) {
                        start = a[i] + delayMs; // disco ocioso: espera um pouco para juntar mais
                    }
                    int j = i;
                    while (j < n && a[j] <= start) {
                        j++;
                    }
                    free = start + FSYNC_MS;
                    for (int k = i; k < j; k++) {
                        done[k] = free;
                    }
                    fsyncs++;
                    i = j;
                }
            }
            default -> { // commit assíncrono: volta na hora; o escritor faz fsync a cada 200 ms
                double tick = 200;
                int i = 0;
                double next = tick;
                while (i < n) {
                    int j = i;
                    while (j < n && a[j] < next) {
                        done[j] = a[j];
                        j++;
                    }
                    lostWorst = Math.max(lostWorst, j - i);
                    if (j > i) {
                        fsyncs++;
                    }
                    i = j;
                    next += tick;
                }
            }
        }
        double[] lat = new double[n];
        for (int i = 0; i < n; i++) {
            lat[i] = done[i] - a[i];
        }
        Arrays.sort(lat);
        double span = (done[n - 1] - a[0]) / 1000.0;
        return new double[] {fsyncs / span, (double) n / fsyncs, pct(lat, 50), pct(lat, 99), n / span, lostWorst};
    }

    static double pct(double[] sorted, double p) {
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, idx)];
    }

    static void groupCommit() {
        System.out.println("premissas: fsync do log = 1 ms; commits chegam como processo de Poisson; 20.000 commits por carga.");
        System.out.println("assíncrono: o commit volta antes do fsync e o escritor de WAL grava a cada 200 ms.\n");
        System.out.printf("%-10s %-30s %10s %10s %9s %9s %11s %10s%n", "carga", "estratégia", "fsyncs/s", "commits/", "p50", "p99",
                "vazão", "perdidos");
        System.out.printf("%-10s %-30s %10s %10s %9s %9s %11s %10s%n", "", "", "", "fsync", "(ms)", "(ms)", "(commits/s)", "num crash");
        String[] names = {"um fsync por commit", "group commit", "group commit + espera 0,5 ms", "assíncrono (sem esperar)"};
        for (int rate : new int[] {500, 2000, 10000}) {
            double[] a = arrivals(rate, 20_000, 5 + rate);
            for (int m = 0; m < 4; m++) {
                double[] r = simulate(a, m == 0 ? 0 : m == 3 ? 2 : 1, m == 2 ? 0.5 : 0);
                System.out.printf("%-10s %-30s %10.0f %10.2f %9.2f %9.2f %11.0f %10s%n", m == 0 ? String.format("%,d/s", rate) : "",
                        names[m], r[0], r[1], r[2], r[3], r[4], m == 3 ? String.format("até %d", (long) r[5]) : "0");
            }
        }
        System.out.println("\nCom um fsync por commit, 1 ms de fsync limita o banco a 1.000 commits/s: acima disso a fila cresce sem parar.");
    }

    // ------------------------------------------------------------------ 6
    static final int PAGE = 8192;
    static final int RECORD = 100;

    /** Checksum simples sobre os 4 valores e o pageLSN. */
    static int checksum(int[] v, long lsn) {
        int h = (int) lsn * 31;
        for (int x : v) {
            h = h * 1_000_003 + x;
        }
        return h;
    }

    static void tornPages() {
        System.out.println("Uma página de 8 KB vai ao disco em dois setores de 4 KB. Aqui: posições s0–s1 e o cabeçalho (pageLSN,");
        System.out.println("checksum) no setor 1; s2–s3 no setor 2. A máquina cai depois do setor 1 e antes do setor 2.\n");
        int[] before = {1000, 1000, 1000, 1000};
        long lsnBefore = 10;
        int[] after = {1000, 1040, 960, 1000}; // LSN 20: s1 += 40; LSN 21: s2 -= 40
        long lsnAfter = 21;
        int[] torn = {after[0], after[1], before[2], before[3]};
        int tornSum = checksum(after, lsnAfter); // o cabeçalho novo foi junto com o setor 1
        boolean detect = checksum(torn, lsnAfter) != tornSum;
        System.out.printf("no disco: s0..s3 = %s, pageLSN=%d (cabeçalho novo), checksum confere? %s%n",
                Arrays.toString(torn), lsnAfter, detect ? "não" : "sim");
        System.out.println("o log tem: LSN 20 (P7.s1 +40) e LSN 21 (P7.s2 −40).\n");
        // sem checksum: redo olha o pageLSN = 21 e pula os dois
        System.out.printf("%-36s %-34s %s%n", "proteção", "o que a recuperação faz", "resultado");
        System.out.printf("%-36s %-34s %s%n", "nenhuma, sem checksum", "pageLSN 21 ≥ 21: pula redo",
                "s2 = " + torn[2] + " (devia ser " + after[2] + "): corrupção silenciosa");
        System.out.printf("%-36s %-34s %s%n", "nenhuma, com checksum", "detecta e não tem com quê",
                "página perdida: restaura do backup");
        int[] fpw = before.clone(); // imagem gravada no log junto com o LSN 20
        fpw[1] += 40;
        fpw[2] -= 40; // + redo do 21
        System.out.printf("%-36s %-34s %s%n", "full page write (estilo Postgres)", "copia a imagem do log, refaz 21",
                "s2 = " + fpw[2] + ": certo");
        System.out.printf("%-36s %-34s %s%n", "doublewrite buffer (estilo InnoDB)", "copia a cópia íntegra",
                "s2 = " + after[2] + ": certo");
        System.out.println();

        // custo numa carga
        Random rnd = new Random(6);
        int updates = 20_000;
        int[] seq = new int[updates];
        for (int i = 0; i < updates; i++) {
            seq[i] = rnd.nextInt(100) < 30 ? rnd.nextInt(20) : rnd.nextInt(2000);
        }
        System.out.println("custo em 20.000 updates sobre 2.000 páginas (30% em 20 páginas quentes); premissas: registro de 100 B,");
        System.out.println("página de 8 KB, cada página suja é escrita uma vez por intervalo de checkpoint.\n");
        System.out.printf("%-18s %12s %12s %14s %14s %16s%n", "checkpoint a cada", "WAL sem FPW", "WAL com FPW", "imagens no WAL",
                "dados (MB)", "dados com dblwr");
        for (int every : new int[] {500, 2000, 10000}) {
            long fpi = 0;
            long pageWrites = 0;
            Set<Integer> touched = new HashSet<>();
            for (int i = 0; i < updates; i++) {
                if (i % every == 0) {
                    pageWrites += touched.size();
                    touched.clear();
                }
                if (touched.add(seq[i])) {
                    fpi++;
                }
            }
            pageWrites += touched.size();
            double walNo = updates * (double) RECORD / 1e6;
            double walFpw = (updates * (double) RECORD + fpi * (double) PAGE) / 1e6;
            double data = pageWrites * (double) PAGE / 1e6;
            System.out.printf("%-18s %10.1f MB %10.1f MB %14d %11.1f MB %13.1f MB%n", String.format("%,d updates", every),
                    walNo, walFpw, fpi, data, data * 2);
        }
        System.out.println("\nFPW pesa no WAL e cai quando o checkpoint fica mais espaçado; doublewrite pesa nas escritas de dados.");
    }

    // ------------------------------------------------------------------ 7
    static void logStyles() {
        // B+tree de folhas com até 200 chaves; split leva a metade para uma página nova
        Random rnd = new Random(7);
        TreeMap<Double, List<Double>> leaves = new TreeMap<>();
        leaves.put(0.0, new ArrayList<>());
        int inserts = 10_000;
        int splits = 0;
        long movedEntries = 0;
        for (int i = 0; i < inserts; i++) {
            double k = rnd.nextDouble();
            Map.Entry<Double, List<Double>> leaf = leaves.floorEntry(k);
            List<Double> keys = leaf.getValue();
            int pos = 0;
            while (pos < keys.size() && keys.get(pos) < k) {
                pos++;
            }
            keys.add(pos, k);
            if (keys.size() > 200) {
                List<Double> right = new ArrayList<>(keys.subList(100, keys.size()));
                keys.subList(100, keys.size()).clear();
                leaves.put(right.get(0), right);
                splits++;
                movedEntries += right.size();
            }
        }
        System.out.printf("10.000 inserts aleatórios numa B+tree com folhas de até 200 chaves (exemplo 30): %d splits, %d entradas movidas.%n",
                splits, movedEntries);
        System.out.println("premissas: entrada de 40 B; cabeçalho de registro 24 B; página de 8 KB.\n");
        // físico: imagem antes+depois dos bytes alterados
        long physInsert = 24 + 2L * (40 + 4 + 24);                     // tupla + ponteiro + cabeçalho da página, antes e depois
        long physSplit = (24 + PAGE) + (24 + 2L * 4 * 200 / 2) + physInsert; // página nova inteira + metade do vetor de slots + pai
        long logicInsert = 24 + 40;
        long physioInsert = 24 + 8 + 40;                               // página, posição, tupla
        long physioSplit = (24 + 8 + movedEntriesPerSplit(movedEntries, splits) * 40) + (24 + 8) + physioInsert;
        long phys = inserts * physInsert + splits * physSplit;
        long logic = inserts * logicInsert;
        long physio = inserts * physioInsert + splits * physioSplit;
        System.out.printf("%-14s %14s %14s %12s   %-40s %s%n", "estilo", "por insert", "por split", "total", "redo precisa de", "undo");
        System.out.printf("%-14s %12d B %12d B %9.2f MB   %-40s %s%n", "físico", physInsert, physSplit, phys / 1e6,
                "nada: copia bytes", "bytes de volta (não serve se a chave mudou de página)");
        System.out.printf("%-14s %12d B %12s %9.2f MB   %-40s %s%n", "lógico", logicInsert, "0 B", logic / 1e6,
                "a árvore inteira consistente", "apagar a chave, onde ela estiver");
        System.out.printf("%-14s %12d B %12d B %9.2f MB   %-40s %s%n", "fisiológico", physioInsert, physioSplit, physio / 1e6,
                "a página consistente (por isso FPW)", "lógico dentro da página, ou lógico na árvore");
        System.out.println("\nARIES loga fisiológico no redo e permite undo lógico: depois de um split, a chave de uma perdedora");
        System.out.println("pode estar em outra página, e o undo a procura pela árvore em vez de voltar bytes no lugar errado.");
    }

    private static long movedEntriesPerSplit(long moved, int splits) {
        return splits == 0 ? 0 : Math.round((double) moved / splits);
    }

    // ------------------------------------------------------------------ 8
    static void archiving() {
        System.out.println("premissas: segmento de WAL de 16 MB; o arquivador copia cada segmento fechado; reprodução do WAL a 100 MB/s;");
        System.out.println("backup base diário, então um PITR reproduz até um dia de WAL (detalhes no exemplo 66).\n");
        System.out.printf("%-14s %-16s %16s %18s %18s%n", "geração", "archive_timeout", "RPO no pior caso", "arquivado por dia",
                "PITR: reproduzir");
        double[] rates = {0.05, 1, 20};
        String[] labels = {"50 KB/s", "1 MB/s", "20 MB/s"};
        for (int i = 0; i < rates.length; i++) {
            double fill = 16 / rates[i];
            double day = rates[i] * 86400 / 1000;
            for (int timeout : new int[] {0, 60}) {
                double rpo = timeout == 0 ? fill : Math.min(fill, timeout);
                double segs = timeout == 0 || fill <= timeout ? 86400 / fill : 86400.0 / timeout;
                double archived = segs * 16 / 1000;
                double replayS = day * 1000 / 100;
                System.out.printf("%-14s %-16s %14s %15.1f GB %18s%n", timeout == 0 ? labels[i] : "",
                        timeout == 0 ? "desligado" : "60 s", fmtSecs(rpo), archived, fmtSecs(replayS));
            }
        }
        System.out.println("\nCom pouca escrita, o segmento demora a encher e o RPO fica grande; o timeout fecha o segmento antes,");
        System.out.println("mas cada um ocupa 16 MB mesmo quase vazio. Réplica por streaming manda o WAL registro a registro: RPO = atraso dela.");
    }

    static String fmtSecs(double s) {
        if (s < 120) {
            return String.format("%.0f s", s);
        }
        if (s < 7200) {
            return String.format("%.1f min", s / 60);
        }
        return String.format("%.1f h", s / 3600);
    }
}
