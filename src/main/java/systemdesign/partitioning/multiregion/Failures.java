package systemdesign.partitioning.multiregion;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static systemdesign.partitioning.multiregion.Regions.*;

/**
 * Queda de região e partição entre regiões, para cada desenho.
 *
 * Carga: 100 escritas/s vindas de cada região, por 240 s. 90% das escritas são na linha do próprio
 * usuário (região de casa = onde ele está); 10% numa de 1.000 linhas compartilhadas (um evento, um
 * estoque), com dona sorteada. Premissas de recuperação:
 *  - ativo-passivo: detectar a queda e promover a réplica leva 30 s + 10 s;
 *  - consenso: eleger um líder novo leva 5 s (timeout de eleição numa WAN);
 *  - dono por região: a posse das linhas NÃO muda de região sozinha.
 */
final class Failures {

    record Outcome(long attempted, long accepted, long rejected, long lost, long conflicting) {
    }

    private record Write(double t, int region, int home, int key) {
    }

    static final double RATE = 100, SECONDS = 240, FROM = 60_000, TO = 180_000;
    static final int SHARED_KEYS = 1000;

    private Failures() {
    }

    private static Write[] workload(long seed) {
        Random rnd = new Random(seed);
        java.util.List<Write> out = new java.util.ArrayList<>();
        for (int r = 0; r < N; r++) {
            double t = 0;
            while (true) {
                t += -1000.0 / RATE * Math.log(1 - rnd.nextDouble());
                if (t > SECONDS * 1000) break;
                boolean shared = rnd.nextDouble() < 0.10;
                int key = shared ? rnd.nextInt(SHARED_KEYS) : -1;
                int home = shared ? key % N : r;
                out.add(new Write(t, r, home, key));
            }
        }
        out.sort((a, b) -> Double.compare(a.t, b.t));
        return out.toArray(Write[]::new);
    }

    /** VA cai em t=60 s e volta em t=180 s. Conta só usuários de SP e FR (os de VA estão sem região). */
    static Outcome regionDown(Design d, long seed) {
        Random rnd = new Random(seed + 7);
        long att = 0, acc = 0, rej = 0, lost = 0;
        for (Write w : workload(seed)) {
            boolean during = w.t >= FROM && w.t < TO;
            if (w.region == VA) {
                // escritas que VA confirmou antes de cair e que ainda não tinham saído da região
                if (w.t < FROM && w.t + Regions.replicationDelay(VA, Design.nearestTo(VA), rnd) > FROM
                        && (d == Design.ATIVO_PASSIVO || d == Design.MULTI_LIDER || d == Design.DONO_POR_REGIAO)) lost++;
                continue;
            }
            if (!during) continue;
            att++;
            boolean ok = switch (d) {
                case ATIVO_PASSIVO -> w.t >= FROM + 40_000;                     // até a promoção, não há primária
                case MULTI_LIDER -> true;
                case DONO_POR_REGIAO -> w.home != VA;                           // linhas de VA ficam sem dona
                case CONSENSO -> w.t >= FROM + 5_000;                           // eleição de um líder novo
            };
            if (ok) acc++; else rej++;
        }
        // no ativo-passivo, também são perdidas as escritas de SP e FR que a primária confirmou e não copiou
        if (d == Design.ATIVO_PASSIVO) {
            for (Write w : workload(seed)) {
                if (w.region == VA || w.t >= FROM) continue;
                double commitAt = w.t + Regions.rtt(w.region, VA, rnd) / 2;
                if (commitAt < FROM && commitAt + Regions.replicationDelay(VA, FR, rnd) > FROM) lost++;
            }
        }
        if (d == Design.CONSENSO) lost = 0;   // tudo o que foi confirmado já estava numa maioria (SP ou FR têm cópia)
        return new Outcome(att, acc, rej, lost, 0);
    }

    /** FR fica isolada das outras duas de t=60 s a t=180 s. Conta todas as escritas da janela. */
    static Outcome partition(Design d, long seed) {
        long att = 0, acc = 0, rej = 0;
        Map<Integer, int[]> sides = new HashMap<>();   // linha compartilhada → escritas no lado de FR e no outro lado
        for (Write w : workload(seed)) {
            if (w.t < FROM || w.t >= TO) continue;
            att++;
            boolean inFr = w.region == FR;
            boolean ok = switch (d) {
                case ATIVO_PASSIVO -> !inFr;                                   // FR não alcança a primária
                case MULTI_LIDER -> true;
                case DONO_POR_REGIAO -> inFr == (w.home == FR);                // só escreve quem está do lado da dona
                case CONSENSO -> !inFr;                                        // FR é minoria
            };
            if (ok) acc++; else rej++;
            if (ok && d == Design.MULTI_LIDER && w.key >= 0) sides.computeIfAbsent(w.key, k -> new int[2])[inFr ? 0 : 1]++;
        }
        long conflicting = 0;
        for (int[] s : sides.values()) if (s[0] > 0 && s[1] > 0) conflicting++;
        return new Outcome(att, acc, rej, 0, conflicting);
    }
}
