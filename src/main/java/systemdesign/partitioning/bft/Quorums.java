package systemdesign.partitioning.bft;

/** Aritmética de quóruns por enumeração exaustiva: menor interseção e pares "perigosos". */
final class Quorums {

    record Result(int n, int q, int minIntersection, long pairs, long dangerous, boolean liveWithFSilent) {
    }

    /**
     * Enumera todos os pares de quóruns de tamanho q em n nós. "Perigoso" = a interseção tem ≤ f nós,
     * ou seja, cabe inteira num conjunto de f faltosos (bizantino) — ou é vazia (crash, f = 0 mentirosos).
     */
    static Result analyze(int n, int q, int f, boolean byzantine) {
        int min = Integer.MAX_VALUE;
        long pairs = 0, dangerous = 0;
        int limit = 1 << n;
        for (int a = 0; a < limit; a++) {
            if (Integer.bitCount(a) != q) continue;
            for (int b = a; b < limit; b++) {
                if (Integer.bitCount(b) != q) continue;
                int inter = Integer.bitCount(a & b);
                pairs++;
                min = Math.min(min, inter);
                if (byzantine ? inter <= f : inter == 0) dangerous++;
            }
        }
        return new Result(n, q, min, pairs, dangerous, n - f >= q);
    }
}
