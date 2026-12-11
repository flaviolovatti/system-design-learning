package systemdesign.dataprocessing.mapreduce;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Log de acesso sintético, dividido em blocos (splits) guardados em 3 máquinas, como no HDFS.
 *
 * Cada linha: {@code 2026-03-01T10:15:30 GET /p/1234 u56789 200}. As páginas seguem uma Zipf
 * (poucas páginas muito visitadas, cauda longa de páginas raras), que é o formato real de tráfego
 * e o que cria a "chave quente" do cenário 3.
 */
final class LogData {

    /** Um bloco do arquivo: as linhas e as máquinas que guardam uma cópia dele. */
    record Split(int id, List<String> lines, int[] replicas, long bytes) {
    }

    private LogData() {
    }

    static List<Split> generate(int lines, int linesPerSplit, int pages, double zipf, int users, int workers, long seed) {
        Random rnd = new Random(seed);
        double[] cdf = zipfCdf(pages, zipf);
        List<Split> splits = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        long bytes = 0;
        for (int i = 0; i < lines; i++) {
            int page = sample(cdf, rnd.nextDouble()) + 1;
            int user = rnd.nextInt(users) + 1;
            int sec = i % 86_400;
            String line = String.format("2026-03-01T%02d:%02d:%02d GET /p/%d u%d 200", sec / 3600, (sec / 60) % 60, sec % 60, page, user);
            cur.add(line);
            bytes += line.length() + 1;
            if (cur.size() == linesPerSplit || i == lines - 1) {
                int id = splits.size();
                int[] rep = new int[3];
                for (int r = 0; r < 3; r++) rep[r] = (id + r * 3) % workers;   // 3 cópias em máquinas diferentes
                splits.add(new Split(id, cur, rep, bytes));
                cur = new ArrayList<>();
                bytes = 0;
            }
        }
        return splits;
    }

    static String page(String line) {
        int a = line.indexOf("/p/") + 3;
        return line.substring(a - 3, line.indexOf(' ', a));
    }

    static String user(String line) {
        int a = line.indexOf(" u") + 1;
        return line.substring(a, line.indexOf(' ', a));
    }

    private static double[] zipfCdf(int n, double s) {
        double[] cdf = new double[n];
        double sum = 0;
        for (int k = 1; k <= n; k++) sum += 1 / Math.pow(k, s);
        double acc = 0;
        for (int k = 1; k <= n; k++) {
            acc += 1 / Math.pow(k, s) / sum;
            cdf[k - 1] = acc;
        }
        return cdf;
    }

    private static int sample(double[] cdf, double u) {
        int lo = 0, hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
