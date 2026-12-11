package systemdesign.casestudies.videostreaming;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Pipeline de transcodificação como um DAG de jobs: dividir → transcodificar cada (segmento, qualidade)
 * → empacotar o manifesto. Simula workers paralelos com escalonamento por lista.
 *
 * Premissas declaradas: custo em segundos de CPU por segundo de vídeo, proporcional aos pixels
 * (240p 0,25 · 360p 0,5 · 480p 1 · 720p 2 · 1080p 4,5); dividir leva 20 s e empacotar 10 s.
 */
final class Transcode {

    static final double[] COST = {0.25, 0.5, 1.0, 2.0, 4.5};
    static final double SPLIT = 20, PACKAGE = 10;

    record Job(int segment, int quality, double cost) {
    }

    record Result(double makespan, double firstPlayable, double totalCpu, double maxTask) {
    }

    /** Um worker transcodifica o arquivo inteiro, qualidade por qualidade (sem dividir). */
    static Result wholeFile(int videoSec, int workers) {
        double[] per = new double[COST.length];
        for (int q = 0; q < COST.length; q++) per[q] = videoSec * COST[q];
        double[] free = new double[workers];
        double first = Double.MAX_VALUE, end = 0, cpu = 0;
        Integer[] order = {0, 1, 2, 3, 4};
        for (int q : order) {
            int w = 0;
            for (int i = 1; i < workers; i++) if (free[i] < free[w]) w = i;
            free[w] += per[q];
            cpu += per[q];
            if (q == 1) first = free[w] + PACKAGE;                 // 360p pronta: dá para publicar
            end = Math.max(end, free[w]);
        }
        return new Result(end + PACKAGE, first, cpu, per[COST.length - 1]);
    }

    /**
     * Divide em segmentos e transcodifica cada (segmento, qualidade) em qualquer worker livre.
     * {@code lowFirst}: as qualidades baixas de todos os segmentos vão antes (publica cedo em 360p).
     */
    static Result segmented(int videoSec, double segSec, int workers, boolean lowFirst) {
        int n = (int) Math.ceil(videoSec / segSec);
        List<Job> jobs = new ArrayList<>();
        for (int s = 0; s < n; s++) for (int q = 0; q < COST.length; q++) jobs.add(new Job(s, q, segSec * COST[q]));
        if (lowFirst) jobs.sort(Comparator.comparingInt(Job::quality).thenComparingInt(Job::segment));
        PriorityQueue<double[]> free = new PriorityQueue<>(Comparator.comparingDouble(a -> a[0]));
        for (int i = 0; i < workers; i++) free.add(new double[]{SPLIT});
        double[] lastOfQuality = new double[COST.length];
        double cpu = 0, end = 0;
        for (Job j : jobs) {
            double[] w = free.poll();
            w[0] += j.cost();
            cpu += j.cost();
            lastOfQuality[j.quality()] = Math.max(lastOfQuality[j.quality()], w[0]);
            end = Math.max(end, w[0]);
            free.add(w);
        }
        double first = Math.max(lastOfQuality[0], lastOfQuality[1]) + PACKAGE;
        return new Result(end + PACKAGE, first, cpu, segSec * COST[COST.length - 1]);
    }
}
