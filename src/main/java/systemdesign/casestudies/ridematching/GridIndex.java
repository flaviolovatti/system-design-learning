package systemdesign.casestudies.ridematching;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

/**
 * Índice geográfico em memória: uma grade de células quadradas, cada uma com o conjunto de motoristas
 * que estão nela (a mesma ideia do geohash do exemplo 35, só que com células de tamanho fixo em km).
 *
 * Atualizar uma posição só mexe no índice quando o motorista troca de célula. Buscar os k mais próximos
 * examina anéis de células em volta do ponto até ter k candidatos e o próximo anel não poder ter ninguém
 * mais perto.
 */
final class GridIndex {

    final double cell;
    private final int n;
    private final Map<Integer, Set<Integer>> cells = new HashMap<>();
    private final Map<Integer, Integer> where = new HashMap<>();
    private final Map<Integer, double[]> pos = new HashMap<>();
    long updates, cellChanges, examined, queries;

    GridIndex(double cellKm) {
        this.cell = cellKm;
        this.n = (int) Math.ceil(City.SIZE / cellKm);
    }

    private int key(double x, double y) {
        int cx = Math.min(n - 1, (int) (x / cell)), cy = Math.min(n - 1, (int) (y / cell));
        return cy * n + cx;
    }

    void update(int id, double x, double y) {
        updates++;
        int k = key(x, y);
        Integer old = where.get(id);
        if (old == null || old != k) {
            if (old != null) cells.get(old).remove(id);
            cells.computeIfAbsent(k, z -> new HashSet<>()).add(id);
            where.put(id, k);
            if (old != null) cellChanges++;
        }
        pos.put(id, new double[]{x, y});
    }

    void remove(int id) {
        Integer old = where.remove(id);
        if (old != null) cells.get(old).remove(id);
        pos.remove(id);
    }

    double[] position(int id) {
        return pos.get(id);
    }

    /** Os k mais próximos em linha reta que passam no filtro. */
    List<Integer> nearest(double x, double y, int k, double maxKm, IntPredicate ok) {
        queries++;
        int cx = Math.min(n - 1, (int) (x / cell)), cy = Math.min(n - 1, (int) (y / cell));
        List<double[]> found = new ArrayList<>();   // {dist, id}
        int maxRing = (int) Math.ceil(maxKm / cell) + 1;
        for (int r = 0; r <= maxRing; r++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    int gx = cx + dx, gy = cy + dy;
                    if (gx < 0 || gy < 0 || gx >= n || gy >= n) continue;
                    Set<Integer> s = cells.get(gy * n + gx);
                    if (s == null) continue;
                    for (int id : s) {
                        examined++;
                        if (!ok.test(id)) continue;
                        double[] p = pos.get(id);
                        double d = City.straight(x, y, p[0], p[1]);
                        if (d <= maxKm) found.add(new double[]{d, id});
                    }
                }
            }
            // depois do anel r, qualquer motorista fora dele está a mais de r*cell do ponto
            if (found.size() >= k) {
                found.sort((a, b) -> Double.compare(a[0], b[0]));
                if (found.get(k - 1)[0] <= r * cell) break;
            }
        }
        found.sort((a, b) -> Double.compare(a[0], b[0]));
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < Math.min(k, found.size()); i++) out.add((int) found.get(i)[1]);
        return out;
    }
}
