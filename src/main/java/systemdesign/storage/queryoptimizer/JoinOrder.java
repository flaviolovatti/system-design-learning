package systemdesign.storage.queryoptimizer;

/**
 * Ordem de joins sobre um catálogo de 6 tabelas, com cardinalidades estimadas pela regra
 * clássica |A ⋈ B| = |A| · |B| / max(ndistinct) e custo C_out (soma das linhas de todos os
 * resultados intermediários). Sem produto cartesiano: só junta conjuntos ligados por aresta.
 */
final class JoinOrder {
    static final String[] NAME = {"cidades", "clientes", "pedidos", "itens", "produtos", "categorias"};
    static final double[] SIZE = {1_000, 100_000, 500_000, 1_500_000, 5_000, 50};
    /** Filtros: cidades.estado = 'AC' (29 de 1.000), pedidos.dia ≥ 335 (30 de 365), categorias.nome = 'Livros' (1 de 50). */
    static final double[] FILTER = {29 / 1000.0, 1, 30 / 365.0, 1, 1, 1 / 50.0};
    /** Arestas (a, b, ndistinct da chave): clientes.cidade, pedidos.cliente, itens.pedido, itens.produto, produtos.categoria. */
    static final int[][] EDGE = {{0, 1}, {1, 2}, {2, 3}, {3, 4}, {4, 5}};
    static final double[] NDV = {1_000, 100_000, 500_000, 5_000, 50};
    static final int N = NAME.length, FULL = (1 << N) - 1;
    static final int[] WRITTEN = {2, 1, 0, 3, 4, 5}; // FROM pedidos, clientes, cidades, itens, produtos, categorias

    final double[] card = new double[1 << N];
    final boolean[] conn = new boolean[1 << N];
    final double[] bestLeft = new double[1 << N];
    final double[] bestBushy = new double[1 << N];
    final int[] splitBushy = new int[1 << N];
    int connectedSubsets, bushyPairs, leftPairs;

    JoinOrder() {
        for (int s = 1; s <= FULL; s++) {
            card[s] = cardinality(s);
            conn[s] = connected(s);
        }
        for (int s = 1; s <= FULL; s++) {
            bestLeft[s] = bestBushy[s] = Double.POSITIVE_INFINITY;
            if (Integer.bitCount(s) == 1) {
                bestLeft[s] = bestBushy[s] = 0;
                continue;
            }
            if (!conn[s]) continue;
            connectedSubsets++;
            for (int r = 0; r < N; r++) {          // left-deep: tira uma tabela do fim
                int rest = s & ~(1 << r);
                if ((s & (1 << r)) == 0 || !conn[rest] || !adjacent(rest, 1 << r)) continue;
                leftPairs++;
                bestLeft[s] = Math.min(bestLeft[s], bestLeft[rest] + card[s]);
            }
            for (int a = (s - 1) & s; a > 0; a = (a - 1) & s) { // bushy: qualquer divisão em dois conjuntos ligados
                int b = s & ~a;
                if (a < b || !conn[a] || !conn[b] || !adjacent(a, b)) continue;
                bushyPairs++;
                double c = bestBushy[a] + bestBushy[b] + card[s];
                if (c < bestBushy[s]) {
                    bestBushy[s] = c;
                    splitBushy[s] = a;
                }
            }
        }
    }

    static double cardinality(int s) {
        double c = 1;
        for (int r = 0; r < N; r++) {
            if ((s & (1 << r)) != 0) {
                c = c * SIZE[r];
                c = c * FILTER[r];
            }
        }
        for (int e = 0; e < EDGE.length; e++) {
            if ((s & (1 << EDGE[e][0])) != 0 && (s & (1 << EDGE[e][1])) != 0) c = c / NDV[e];
        }
        return c;
    }

    static boolean adjacent(int a, int b) {
        for (int[] e : EDGE) {
            int x = 1 << e[0], y = 1 << e[1];
            if (((a & x) != 0 && (b & y) != 0) || ((a & y) != 0 && (b & x) != 0)) return true;
        }
        return false;
    }

    static boolean connected(int s) {
        int start = Integer.lowestOneBit(s), seen = start, grow = start;
        while (grow != 0) {
            int next = 0;
            for (int r = 0; r < N; r++) {
                int bit = 1 << r;
                if ((s & bit) != 0 && (seen & bit) == 0 && adjacent(grow, bit)) next |= bit;
            }
            seen |= next;
            grow = next;
        }
        return seen == s;
    }

    /** C_out de uma ordem left-deep, ou NaN se em algum passo surgir produto cartesiano. */
    double leftDeep(int[] order) {
        int s = 1 << order[0];
        double total = 0;
        for (int k = 1; k < order.length; k++) {
            if (!adjacent(s, 1 << order[k])) return Double.NaN;
            s |= 1 << order[k];
            total += card[s];
        }
        return total;
    }

    /** Guloso: começa pela menor tabela filtrada e acrescenta a vizinha que dá o menor resultado. */
    int[] greedy() {
        int first = 0;
        for (int r = 1; r < N; r++) if (card[1 << r] < card[1 << first]) first = r;
        int[] order = new int[N];
        order[0] = first;
        int s = 1 << first;
        for (int k = 1; k < N; k++) {
            int best = -1;
            for (int r = 0; r < N; r++) {
                if ((s & (1 << r)) != 0 || !adjacent(s, 1 << r)) continue;
                if (best < 0 || card[s | (1 << r)] < card[s | (1 << best)]) best = r;
            }
            order[k] = best;
            s |= 1 << best;
        }
        return order;
    }

    String bushyTree(int s) {
        if (Integer.bitCount(s) == 1) return NAME[Integer.numberOfTrailingZeros(s)];
        int a = splitBushy[s], b = s & ~a;
        if (card[a] > card[b]) { int t = a; a = b; b = t; }
        return "(" + bushyTree(a) + " ⋈ " + bushyTree(b) + ")";
    }

    static String names(int[] order) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < order.length; i++) sb.append(i == 0 ? "" : " → ").append(NAME[order[i]]);
        return sb.toString();
    }
}
