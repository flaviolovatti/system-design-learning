package systemdesign.casestudies.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Presença ("online", "visto por último"): quantas atualizações o sistema precisa mandar.
 *
 * Cada usuário tem {@code contacts} contatos. Durante 1 hora, a conexão do celular cai sozinha de vez em
 * quando (troca de rede, túnel, app em segundo plano) e volta em poucos segundos: são as PISCADAS.
 * Alguns usuários também saem de verdade e voltam depois de um tempo.
 *
 * Estratégias, da mais ingênua para a usada na prática:
 *  A) cada mudança vai para todos os contatos online;
 *  B) só para quem está com a tela de contatos/conversa aberta (inscrito naquele usuário);
 *  C) B + atraso de {@code graceS} s antes de anunciar "offline": quem volta antes disso não gera evento;
 *  D) C + agrupar: cada inscrito recebe no máximo um lote a cada {@code batchS} s.
 */
final class Presence {

    record Result(String name, long messages, double perUserHour, long falseOffline) {
    }

    private record Change(double t, int user, boolean online) {
    }

    private Presence() {
    }

    static List<Result> simulate(int users, int contacts, double viewingFraction, double graceS, double batchS, long seed) {
        Random rnd = new Random(seed);
        int[][] friends = new int[users][contacts];
        for (int u = 0; u < users; u++) for (int i = 0; i < contacts; i++) friends[u][i] = rnd.nextInt(users);
        boolean[] viewing = new boolean[users];
        for (int u = 0; u < users; u++) viewing[u] = rnd.nextDouble() < viewingFraction;

        double hour = 3600_000;
        List<List<double[]>> offline = new ArrayList<>();     // por usuário: intervalos [início, fim] offline
        List<Change> changes = new ArrayList<>();
        for (int u = 0; u < users; u++) {
            List<double[]> gaps = new ArrayList<>();
            for (double t = expMs(rnd, 15 * 60_000); t < hour; t += expMs(rnd, 15 * 60_000)) {
                double dur = 2_000 + expMs(rnd, 10_000);           // piscada: 2 s + exponencial de média 10 s
                gaps.add(new double[]{t, t + dur});
            }
            if (rnd.nextDouble() < 0.2) {                      // 20% saem de verdade uma vez, por 10 a 40 min
                double t = rnd.nextDouble() * hour;
                gaps.add(new double[]{t, t + 600_000 + rnd.nextDouble() * 1_800_000});
            }
            gaps.sort((a, b) -> Double.compare(a[0], b[0]));
            List<double[]> merged = new ArrayList<>();
            for (double[] g : gaps) {
                if (!merged.isEmpty() && g[0] <= merged.get(merged.size() - 1)[1]) merged.get(merged.size() - 1)[1] = Math.max(merged.get(merged.size() - 1)[1], g[1]);
                else merged.add(g);
            }
            offline.add(merged);
            for (double[] g : merged) {
                changes.add(new Change(g[0], u, false));
                if (g[1] < hour) changes.add(new Change(g[1], u, true));
            }
        }

        long a = 0, b = 0, c = 0, falseOffline = 0;
        long[] lastBatch = new long[users];
        java.util.Arrays.fill(lastBatch, Long.MIN_VALUE);
        long d = 0;
        List<double[]> visibleEvents = new ArrayList<>();      // {tempo, usuário} dos eventos que sobram em C
        for (Change ch : changes) {
            int u = ch.user();
            for (int f : friends[u]) {
                if (online(offline.get(f), ch.t())) {
                    a++;
                    if (viewing[f]) b++;
                }
            }
            // estratégia C: offline só é anunciado se durar mais que a carência; a volta só se o offline foi anunciado
            double[] gap = gapAt(offline.get(u), ch.t(), ch.online());
            boolean announced = gap[1] - gap[0] > graceS * 1000;
            if (!announced) continue;
            if (!ch.online() && gap[1] - gap[0] < 60_000) falseOffline++;   // anunciado, mas voltou em menos de 1 min
            double when = ch.online() ? ch.t() : ch.t() + graceS * 1000;
            for (int f : friends[u]) {
                if (viewing[f] && online(offline.get(f), when)) {
                    c++;
                    long slot = (long) (when / (batchS * 1000));
                    if (lastBatch[f] != slot) { d++; lastBatch[f] = slot; }
                }
            }
        }
        List<Result> out = new ArrayList<>();
        out.add(new Result("A) cada mudança para todos os contatos online", a, (double) a / users, 0));
        out.add(new Result("B) só para quem está olhando", b, (double) b / users, 0));
        out.add(new Result("C) B + carência de " + (int) graceS + " s para \"offline\"", c, (double) c / users, falseOffline));
        out.add(new Result("D) C + lotes de " + (int) batchS + " s por inscrito", d, (double) d / users, falseOffline));
        return out;
    }

    /** Heartbeat a cada {@code intervalS}, timeout de {@code timeoutS}: quanto demora para notar um celular que sumiu sem fechar a conexão. */
    static double[] detectionDelays(int samples, double intervalS, double timeoutS, long seed) {
        Random rnd = new Random(seed);
        double[] d = new double[samples];
        for (int i = 0; i < samples; i++) {
            double sinceLastBeat = rnd.nextDouble() * intervalS;   // o último heartbeat foi há esse tempo
            d[i] = timeoutS - sinceLastBeat;
        }
        java.util.Arrays.sort(d);
        return d;
    }

    private static boolean online(List<double[]> gaps, double t) {
        for (double[] g : gaps) if (t >= g[0] && t < g[1]) return false;
        return true;
    }

    private static double[] gapAt(List<double[]> gaps, double t, boolean cameBack) {
        for (double[] g : gaps) if (cameBack ? g[1] == t : g[0] == t) return g;
        return new double[]{t, t};
    }

    private static double expMs(Random rnd, double meanMs) {
        return -Math.log(1 - rnd.nextDouble()) * meanMs;
    }
}
