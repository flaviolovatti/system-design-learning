package systemdesign.casestudies.adclicks;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Gera 10 minutos de cliques, determinísticos para uma semente. Premissas (todas da demo, não de produção):
 *
 *  - 1.000 cliques/s em 5.000 anúncios com popularidade Zipf (s = 1);
 *  - um anúncio viral (ad 0) recebe +600 cliques/s entre 2:00 e 8:00;
 *  - atraso até o pipeline: 90% chegam em ~0,2 s, 8% em segundos, 2% ficam offline (média de 90 s, até 15 min);
 *  - 3% dos cliques são reenviados pelo cliente 0,5 a 3 s depois (mesmo click_id);
 *  - 0,1% são reentregues 12 a 20 min depois (consumidor que reprocessa depois de uma queda);
 *  - 30% vêm do app v2 (usado no cenário do bug);
 *  - um robô clica 50 vezes por segundo no ad 42 entre 5:00 e 6:00, de um IP só;
 *  - 3% dos usuários legítimos saem pelo mesmo IP (NAT de um escritório).
 */
final class Workload {

    static final int ADS = 5_000, BASE_RATE = 1_000, VIRAL_RATE = 600, SECONDS = 600;
    static final int BOT_AD = 42, BOT_IP = 9_999_999, OFFICE_IP = 1;

    private Workload() {
    }

    /** Todos os cliques, ordenados pela chegada ao pipeline. */
    static List<Click> generate(long seed) {
        Random rnd = new Random(seed);
        double[] cdf = zipfCdf(ADS, 1.0);
        List<Click> out = new ArrayList<>(700_000);
        long id = 1;
        for (int s = 0; s < SECONDS; s++) {
            int viral = s >= 120 && s < 480 ? VIRAL_RATE : 0;
            for (int i = 0; i < BASE_RATE + viral; i++) {
                long ev = s * 1000L + rnd.nextInt(1000);
                int ad = i < viral ? 0 : 1 + pick(cdf, rnd.nextDouble());
                int user = rnd.nextInt(200_000);
                int ip = rnd.nextDouble() < 0.03 ? OFFICE_IP : 100 + user;
                long arrive = ev + delay(rnd);
                boolean v2 = rnd.nextDouble() < 0.30;
                Click c = new Click(id++, ad, user, ip, ev, arrive, false, false, v2);
                out.add(c);
                double r = rnd.nextDouble();
                if (r < 0.03) {
                    out.add(new Click(c.id(), ad, user, ip, ev, arrive + 500 + rnd.nextInt(2_500), true, false, v2));
                } else if (r < 0.031) {
                    out.add(new Click(c.id(), ad, user, ip, ev, arrive + 720_000 + rnd.nextInt(480_000), true, false, v2));
                }
            }
            if (s >= 300 && s < 360) {
                for (int i = 0; i < 50; i++) {
                    long ev = s * 1000L + rnd.nextInt(1000);
                    out.add(new Click(id++, BOT_AD, 9_000_000 + rnd.nextInt(5), BOT_IP, ev, ev + 30 + rnd.nextInt(100), false, true, false));
                }
            }
        }
        out.sort(Comparator.comparingLong(Click::arriveMs).thenComparingLong(Click::id));
        return out;
    }

    private static long delay(Random rnd) {
        double r = rnd.nextDouble();
        if (r < 0.90) return 20 + (long) (-150 * Math.log(1 - rnd.nextDouble()));
        if (r < 0.98) return (long) (-3_000 * Math.log(1 - rnd.nextDouble()));
        return Math.min(900_000, (long) (-90_000 * Math.log(1 - rnd.nextDouble())));
    }

    private static double[] zipfCdf(int n, double s) {
        double[] w = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) sum += (w[i] = 1 / Math.pow(i + 1, s));
        double acc = 0;
        for (int i = 0; i < n; i++) w[i] = (acc += w[i]) / sum;
        return w;
    }

    private static int pick(double[] cdf, double u) {
        int lo = 0, hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
