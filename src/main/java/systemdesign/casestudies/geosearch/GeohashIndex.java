package systemdesign.casestudies.geosearch;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Índice por geohash num mapa ORDENADO, como o Redis GEO faz num sorted set.
 *
 * Cada ponto é guardado com a chave "geohash de 12 caracteres + id". Como chaves com o mesmo prefixo
 * ficam juntas na ordem, "todos os pontos da célula 6gyf4" é uma varredura de intervalo
 * [6gyf4, 6gyf4~). A precisão é escolhida na consulta, não na indexação.
 */
final class GeohashIndex {

    static final int STORED_PRECISION = 12;

    /** O resultado de uma consulta e quanto ela custou. */
    record Result(List<Geo.Point> points, int cells, long examined) {
    }

    private final TreeMap<String, Geo.Point> sorted = new TreeMap<>();
    private final Map<Integer, String> keyOf = new HashMap<>();

    void add(Geo.Point p) {
        String key = Geohash.encode(p.lat(), p.lon(), STORED_PRECISION) + "#" + p.id();
        sorted.put(key, p);
        keyOf.put(p.id(), key);
    }

    /** Move um ponto. Devolve true se a chave mudou (o ponto mudou de célula de 12 caracteres). */
    boolean move(Geo.Point p) {
        String old = keyOf.get(p.id());
        String key = Geohash.encode(p.lat(), p.lon(), STORED_PRECISION) + "#" + p.id();
        if (key.equals(old)) return false;
        sorted.remove(old);
        sorted.put(key, p);
        keyOf.put(p.id(), key);
        return true;
    }

    /** Pontos de uma célula: varredura de intervalo pelo prefixo. */
    Collection<Geo.Point> cell(String prefix) {
        NavigableMap<String, Geo.Point> range = sorted.subMap(prefix, true, prefix + "~", false);
        return range.values();
    }

    /** Raio: a célula do centro + as 8 vizinhas, na maior precisão que cobre o raio. */
    Result radiusNineCells(double lat, double lon, double r) {
        String center = Geohash.encode(lat, lon, Geohash.precisionFor(r, lat));
        List<String> cells = new ArrayList<>();
        cells.add(center);
        cells.addAll(Geohash.neighbors(center));
        return scan(cells, lat, lon, r);
    }

    /** Raio: todas as células de uma precisão dada que tocam o círculo. */
    Result radiusCover(double lat, double lon, double r, int precision) {
        return scan(new ArrayList<>(Geohash.cover(lat, lon, r, precision)), lat, lon, r);
    }

    /** Só a célula do centro: o erro clássico de esquecer a borda. */
    Result radiusOwnCellOnly(double lat, double lon, double r) {
        return scan(List.of(Geohash.encode(lat, lon, Geohash.precisionFor(r, lat))), lat, lon, r);
    }

    private Result scan(List<String> cells, double lat, double lon, double r) {
        List<Geo.Point> out = new ArrayList<>();
        long examined = 0;
        for (String c : cells) {
            for (Geo.Point p : cell(c)) {
                examined++;
                if (Geo.distance(lat, lon, p.lat(), p.lon()) <= r) out.add(p);
            }
        }
        return new Result(out, cells.size(), examined);
    }

    /** k mais próximos: busca por raio que dobra até achar k (e confere que o k-ésimo está dentro do raio). */
    Result nearest(double lat, double lon, int k, double startRadius) {
        long examined = 0;
        int cells = 0;
        for (double r = startRadius; ; r *= 2) {
            Result res = radiusNineCells(lat, lon, r);
            examined += res.examined();
            cells += res.cells();
            if (res.points().size() >= k) {
                List<Geo.Point> pts = new ArrayList<>(res.points());
                pts.sort(Comparator.comparingDouble(p -> Geo.distance(lat, lon, p.lat(), p.lon())));
                return new Result(pts.subList(0, k), cells, examined);
            }
        }
    }

    int size() {
        return sorted.size();
    }

    /** Quantos pontos há em cada prefixo de tamanho n (para ver o desbalanceamento de um sharding por região). */
    Map<String, Integer> countByPrefix(int n) {
        Map<String, Integer> out = new TreeMap<>();
        for (String k : sorted.keySet()) out.merge(k.substring(0, n), 1, Integer::sum);
        return out;
    }
}
