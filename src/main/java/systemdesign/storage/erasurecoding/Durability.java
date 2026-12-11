package systemdesign.storage.erasurecoding;

import java.util.PriorityQueue;
import java.util.Random;

/**
 * Durabilidade de um grupo de n discos que guarda um conjunto de fragmentos e tolera m perdas.
 * Dados se perdem quando, em algum momento, m+1 discos do grupo estão falhos ao mesmo tempo
 * (um disco falho fica fora até o reparo terminar).
 *
 * Duas formas de calcular, e a demo usa as duas:
 *  - CADEIA DE MARKOV: o estado é quantos discos estão falhos (0..m; m+1 = perda). De i vai para i+1 com
 *    taxa (n−i)·λ (λ = taxa de falha por disco) e volta para i−1 com taxa i·μ (μ = 1/MTTR, reparos em paralelo).
 *    O tempo médio até a perda (MTTDL) sai de um sistema linear pequeno ({@link #mttdlYears}).
 *    Quando μ ≫ λ, ele se aproxima da fórmula clássica MTTDL ≈ m! · μ^m / (λ^(m+1) · n·(n−1)·…·(n−m))
 *    ({@link #mttdlApproxYears}). Probabilidade de perda num ano ≈ 1 − e^(−1/MTTDL).
 *  - MONTE CARLO: simula falhas e reparos. Só consegue medir probabilidades grandes (com discos que
 *    falham muito e reparos lentos); serve para conferir a fórmula, não para os casos reais, em que a
 *    perda é tão rara (1 em bilhões) que nenhuma simulação viável a observaria.
 */
final class Durability {

    private Durability() {
    }

    /** MTTDL exato da cadeia de nascimento e morte (resolve T_i = 1/r_i + subida·T_(i+1) + descida·T_(i−1)). */
    static double mttdlYears(int n, int m, double afr, double mttrHours) {
        double lambda = afrToRate(afr), mu = 365.0 * 24 / mttrHours;
        int size = m + 1;
        double[][] a = new double[size][size + 1];
        for (int i = 0; i < size; i++) {
            double up = (n - i) * lambda, down = i * mu, total = up + down;
            a[i][i] = 1;
            if (i + 1 < size) a[i][i + 1] = -up / total;     // i+1 = m+1 é a perda: T = 0
            if (i > 0) a[i][i - 1] = -down / total;
            a[i][size] = 1 / total;
        }
        for (int c = 0; c < size; c++) {
            for (int r = 0; r < size; r++) {
                if (r == c || a[r][c] == 0) continue;
                double f = a[r][c] / a[c][c];
                for (int j = c; j <= size; j++) a[r][j] -= f * a[c][j];
            }
        }
        return a[0][size] / a[0][0];
    }

    /** A aproximação clássica, válida quando o reparo é muito mais rápido que as falhas. */
    static double mttdlApproxYears(int n, int m, double afr, double mttrHours) {
        double lambda = afrToRate(afr);                 // falhas por ano por disco
        double mu = 365.0 * 24 / mttrHours;             // reparos por ano
        double num = factorial(m) * Math.pow(mu, m);
        double den = Math.pow(lambda, m + 1);
        for (int i = 0; i <= m; i++) den *= (n - i);
        return num / den;
    }

    static double annualLossProbability(int n, int m, double afr, double mttrHours) {
        return -Math.expm1(-1.0 / mttdlYears(n, m, afr, mttrHours));
    }

    static double annualLossProbabilityApprox(int n, int m, double afr, double mttrHours) {
        return -Math.expm1(-1.0 / mttdlApproxYears(n, m, afr, mttrHours));
    }

    /** AFR (fração de discos que falham por ano) → taxa exponencial λ. */
    static double afrToRate(double afr) {
        return -Math.log(1 - afr);
    }

    /**
     * Simula {@code groups} grupos independentes por {@code years} anos e devolve a fração de grupos
     * que perderam dados (pelo menos uma vez). Falhas e reparos exponenciais, como na fórmula.
     */
    static double monteCarloLossFraction(int n, int m, double afr, double mttrHours, double years, int groups, long seed) {
        Random rnd = new Random(seed);
        double lambda = afrToRate(afr);
        double mu = 365.0 * 24 / mttrHours;
        int lost = 0;
        for (int g = 0; g < groups; g++) {
            PriorityQueue<double[]> events = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));   // {tempo, 0=falha|1=reparo, disco}
            for (int d = 0; d < n; d++) events.add(new double[]{exp(rnd, lambda), 0, d});
            int down = 0;
            while (!events.isEmpty()) {
                double[] e = events.poll();
                if (e[0] > years) break;
                if (e[1] == 0) {
                    down++;
                    if (down > m) { lost++; break; }
                    events.add(new double[]{e[0] + exp(rnd, mu), 1, e[2]});
                } else {
                    down--;
                    events.add(new double[]{e[0] + exp(rnd, lambda), 0, e[2]});
                }
            }
        }
        return (double) lost / groups;
    }

    private static double exp(Random rnd, double rate) {
        return -Math.log(1 - rnd.nextDouble()) / rate;
    }

    private static double factorial(int m) {
        double f = 1;
        for (int i = 2; i <= m; i++) f *= i;
        return f;
    }

    /** "Noves" de durabilidade anual: 0,999999 → 6. */
    static double nines(double lossProbability) {
        return -Math.log10(lossProbability);
    }
}
