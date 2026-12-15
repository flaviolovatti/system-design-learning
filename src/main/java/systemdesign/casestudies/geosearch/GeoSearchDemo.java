package systemdesign.casestudies.geosearch;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Estudo de caso: "restaurantes num raio de 2 km" e "os 10 motoristas mais próximos", em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/35-proximity-search.html.
 *
 * Os dados imitam uma cidade: 200 mil pontos num quadrado de ~40 km em volta de São Paulo, 75% em
 * seis bairros densos (gaussianas de ~1 km) e 25% espalhados. A densidade desigual é o que separa
 * os índices de célula fixa (geohash) dos adaptativos (quadtree).
 */
public class GeoSearchDemo {

    static final double MIN_LAT = -23.73, MAX_LAT = -23.37, MIN_LON = -46.83, MAX_LON = -46.43;
    static final double[][] HOODS = {
            {-23.5480, -46.6360, 0.008}, {-23.5614, -46.6559, 0.006}, {-23.5670, -46.6900, 0.009},
            {-23.6000, -46.6650, 0.010}, {-23.5400, -46.5760, 0.011}, {-23.5020, -46.6250, 0.012}};
    static final double PAULISTA_LAT = -23.5614, PAULISTA_LON = -46.6559;     // centro de um bairro denso
    static final double EDGE_LAT = -23.7000, EDGE_LON = -46.4800;             // periferia, poucos pontos
    static final int N = 200_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        List<Geo.Point> pts = city(N, 42);
        GeohashIndex gh = new GeohashIndex();
        QuadTree qt = new QuadTree(MIN_LAT, MAX_LAT, MIN_LON, MAX_LON, 64);
        for (Geo.Point p : pts) {
            gh.add(p);
            qt.insert(p);
        }
        scenario1_fullScan(pts);
        scenario2_geohash();
        scenario3_geohashRadius(pts, gh);
        scenario4_borders(gh);
        scenario5_quadtree(gh, qt);
        scenario6_nearest(pts, gh, qt);
        scenario7_movingDrivers();
    }

    /** A linha de base: calcular a distância até todos. */
    static void scenario1_fullScan(List<Geo.Point> pts) {
        title("Cenário 1 — Varredura completa: pontos a até 2 km da Av. Paulista (200 mil pontos)");
        int found = 0;
        for (Geo.Point p : pts) if (Geo.distance(PAULISTA_LAT, PAULISTA_LON, p.lat(), p.lon()) <= 2_000) found++;
        double ms = timeMs(50, () -> {
            int c = 0;
            for (Geo.Point p : pts) if (Geo.distance(PAULISTA_LAT, PAULISTA_LON, p.lat(), p.lon()) <= 2_000) c++;
            return c;
        });
        System.out.printf("  encontrados: %s · examinados: %s (todos) · %.2f ms por consulta%n", fmt(found), fmt(pts.size()), ms);
        System.out.printf("  » A 1.000 consultas por segundo, isso seriam %s cálculos de distância por segundo, e cresce com o número de pontos.%n", fmt(1000L * pts.size()));
        System.out.println("  » Um índice espacial tem um objetivo: examinar só os pontos que PODEM estar perto.");
    }

    /** O que é um geohash e o tamanho das células. */
    static void scenario2_geohash() {
        title("Cenário 2 — Geohash: prefixo comum = célula comum");
        String h = Geohash.encode(PAULISTA_LAT, PAULISTA_LON, 12);
        System.out.printf("  Av. Paulista (%.4f, %.4f) → %s%n", PAULISTA_LAT, PAULISTA_LON, h);
        System.out.printf("  bits dos 3 primeiros caracteres (lon, lat, lon, lat, ...): %s%n", Geohash.bits(h.substring(0, 3)));
        System.out.printf("  %-10s %-12s %s%n", "precisão", "célula", "tamanho (largura × altura)");
        for (int p = 1; p <= 9; p++) {
            double[] s = Geohash.cellSizeMeters(p, PAULISTA_LAT);
            System.out.printf("  %-10d %-12s %s%n", p, h.substring(0, p), size(s[0]) + " × " + size(s[1]));
        }
        System.out.println("  » Cada caractere divide a célula em 32 (5 bits). Pares de caracteres alternam entre células quadradas e 2:1.");
        System.out.println("  » Em São Paulo as células são ~8% mais estreitas que no equador: um grau de longitude encolhe com cos(latitude).");
    }

    /** Busca por raio com geohash: célula + 8 vizinhas, ou cobertura com células menores. */
    static void scenario3_geohashRadius(List<Geo.Point> pts, GeohashIndex gh) {
        title("Cenário 3 — Raio de 2 km com geohash (Av. Paulista)");
        System.out.printf("  %-34s %8s %12s %12s %12s%n", "estratégia", "células", "examinados", "encontrados", "ms/consulta");
        GeohashIndex.Result nine = gh.radiusNineCells(PAULISTA_LAT, PAULISTA_LON, 2_000);
        int p9 = Geohash.precisionFor(2_000, PAULISTA_LAT);
        row("centro + 8 vizinhas, precisão " + p9, nine.cells(), nine.examined(), nine.points().size(),
                timeMs(200, () -> gh.radiusNineCells(PAULISTA_LAT, PAULISTA_LON, 2_000).points().size()));
        for (int p = 6; p <= 7; p++) {
            int pp = p;
            GeohashIndex.Result c = gh.radiusCover(PAULISTA_LAT, PAULISTA_LON, 2_000, p);
            row("cobertura com precisão " + p, c.cells(), c.examined(), c.points().size(),
                    timeMs(200, () -> gh.radiusCover(PAULISTA_LAT, PAULISTA_LON, 2_000, pp).points().size()));
        }
        row("varredura completa", 1, pts.size(), nine.points().size(), timeMs(20, () -> {
            int c = 0;
            for (Geo.Point p : pts) if (Geo.distance(PAULISTA_LAT, PAULISTA_LON, p.lat(), p.lon()) <= 2_000) c++;
            return c;
        }));
        System.out.printf("  » As 9 células de precisão %d somam uma área ~%.0fx a do círculo: muito candidato à toa no centro denso.%n", p9,
                9 * area(Geohash.cellSizeMeters(p9, PAULISTA_LAT)) / (Math.PI * 2_000 * 2_000));
        System.out.println("  » Células menores cobrem o círculo mais justo, ao custo de mais varreduras de intervalo. As três dão o mesmo resultado.");
    }

    /** O problema da borda. */
    static void scenario4_borders(GeohashIndex gh) {
        title("Cenário 4 — Bordas: perto não quer dizer mesmo prefixo");
        int p = Geohash.precisionFor(2_000, PAULISTA_LAT);
        double[] cell = Geohash.bounds(Geohash.encode(PAULISTA_LAT, PAULISTA_LON, p));
        double lat = (cell[0] + cell[1]) / 2, lon = cell[3] - 20 / Geo.metersPerDegreeLon(lat);   // 20 m da borda leste
        GeohashIndex.Result own = gh.radiusOwnCellOnly(lat, lon, 2_000), nine = gh.radiusNineCells(lat, lon, 2_000);
        System.out.printf("  busca de 2 km a 20 m da borda leste da célula %s:%n", Geohash.encode(lat, lon, p));
        System.out.printf("    só a própria célula: %s encontrados · com as 8 vizinhas: %s → %s perdidos (%.0f%%)%n",
                fmt(own.points().size()), fmt(nine.points().size()), fmt(nine.points().size() - own.points().size()),
                100.0 * (nine.points().size() - own.points().size()) / nine.points().size());
        // dois pontos a 2 m um do outro, separados pela borda de uma célula grande (precisão 4)
        double[] big = Geohash.bounds(Geohash.encode(PAULISTA_LAT, PAULISTA_LON, 4));
        double bLat = (big[0] + big[1]) / 2, eps = 1 / Geo.metersPerDegreeLon(bLat);
        String a = Geohash.encode(bLat, big[3] - eps, 9), b = Geohash.encode(bLat, big[3] + eps, 9);
        int common = 0;
        while (common < a.length() && a.charAt(common) == b.charAt(common)) common++;
        System.out.printf("  dois pontos a %.0f m um do outro, um de cada lado de uma borda: %s × %s (prefixo comum: %d caractere%s)%n",
                Geo.distance(bLat, big[3] - eps, bLat, big[3] + eps), a, b, common, common == 1 ? "" : "s");
        System.out.println("  » Prefixo comum implica perto; perto NÃO implica prefixo comum. Sempre consulte as vizinhas.");
    }

    /** Quadtree: células que se adaptam à densidade. */
    static void scenario5_quadtree(GeohashIndex gh, QuadTree qt) {
        title("Cenário 5 — Quadtree (no máximo 64 pontos por folha) × geohash, no centro e na periferia");
        int[] s = qt.stats();
        System.out.printf("  %s folhas, %s nós, profundidade máxima %d%n", fmt(s[0]), fmt(s[1]), s[2]);
        for (double[] where : new double[][]{{PAULISTA_LAT, PAULISTA_LON}, {EDGE_LAT, EDGE_LON}}) {
            double[] leaf = qt.leafAt(where[0], where[1]);
            System.out.printf("  folha na %s: profundidade %.0f, %s × %s, %.0f pontos%n", where[0] == PAULISTA_LAT ? "Av. Paulista" : "periferia",
                    leaf[0], size(leaf[1]), size(leaf[2]), leaf[3]);
        }
        System.out.printf("  %-24s %-24s %10s %12s %12s%n", "raio de 2 km em", "índice", "células", "examinados", "encontrados");
        for (double[] where : new double[][]{{PAULISTA_LAT, PAULISTA_LON}, {EDGE_LAT, EDGE_LON}}) {
            String label = where[0] == PAULISTA_LAT ? "Av. Paulista" : "periferia";
            GeohashIndex.Result g = gh.radiusNineCells(where[0], where[1], 2_000);
            GeohashIndex.Result g7 = gh.radiusCover(where[0], where[1], 2_000, 7);
            QuadTree.Result q = qt.radius(where[0], where[1], 2_000);
            System.out.printf("  %-24s %-24s %10d %12s %12s%n", label, "geohash, 9 células", g.cells(), fmt(g.examined()), fmt(g.points().size()));
            System.out.printf("  %-24s %-24s %10d %12s %12s%n", "", "geohash, cobertura p7", g7.cells(), fmt(g7.examined()), fmt(g7.points().size()));
            System.out.printf("  %-24s %-24s %10d %12s %12s%n", "", "quadtree", q.nodesVisited(), fmt(q.examined()), fmt(q.points().size()));
        }
        System.out.println("  » No centro, as folhas têm ~80 m: o círculo é coberto por centenas delas, bem justo (examinados ≈ encontrados).");
        System.out.println("    Na periferia, 27 nós bastam. A quadtree ajusta o tamanho da célula sozinha; o geohash precisa que você escolha.");
        System.out.println("  » O geohash de célula fixa é ótimo onde a densidade é uniforme. Com densidade desigual, ou se escolhe a");
        System.out.println("    precisão por região, ou se usa uma estrutura adaptativa (quadtree, R-tree).");
    }

    /** k vizinhos mais próximos. */
    static void scenario6_nearest(List<Geo.Point> pts, GeohashIndex gh, QuadTree qt) {
        title("Cenário 6 — Os 10 mais próximos");
        System.out.printf("  %-14s %-34s %12s %16s%n", "onde", "estratégia", "examinados", "10º mais perto");
        for (double[] where : new double[][]{{PAULISTA_LAT, PAULISTA_LON}, {EDGE_LAT, EDGE_LON}}) {
            String label = where[0] == PAULISTA_LAT ? "Av. Paulista" : "periferia";
            GeohashIndex.Result g = gh.nearest(where[0], where[1], 10, 100);
            QuadTree.Result q = qt.nearest(where[0], where[1], 10);
            double exact = exactKth(pts, where[0], where[1], 10);
            System.out.printf("  %-14s %-34s %12s %16s%n", label, "geohash, raio dobrando desde 100 m", fmt(g.examined()), size(kth(g.points(), where)));
            System.out.printf("  %-14s %-34s %12s %16s%n", "", "quadtree, best-first", fmt(q.examined()), size(kth(q.points(), where)));
            System.out.printf("  %-14s %-34s %12s %16s%n", "", "varredura completa", fmt(pts.size()), size(exact));
        }
        System.out.println("  » As três acham os mesmos 10. O raio que dobra precisa de várias rodadas onde há poucos pontos;");
        System.out.println("    o best-first da quadtree abre sempre a célula mais próxima ainda não aberta e para quando tem 10.");
    }

    /** Motoristas em movimento: atualização constante e sharding por região. */
    static void scenario7_movingDrivers() {
        title("Cenário 7 — 20 mil motoristas andando a 36 km/h, posição nova a cada 4 s");
        List<Geo.Point> drivers = city(20_000, 7);
        Random rnd = new Random(3);
        double[] heading = new double[drivers.size()];
        for (int i = 0; i < heading.length; i++) heading[i] = rnd.nextDouble() * 2 * Math.PI;
        List<Geo.Point> moved = new ArrayList<>(drivers.size());
        for (int i = 0; i < drivers.size(); i++) {
            Geo.Point d = drivers.get(i);
            double step = 40;                                   // 10 m/s × 4 s
            double lat = d.lat() + step * Math.sin(heading[i]) / Geo.METERS_PER_DEGREE_LAT;
            double lon = d.lon() + step * Math.cos(heading[i]) / Geo.metersPerDegreeLon(d.lat());
            moved.add(new Geo.Point(d.id(), lat, lon));
        }
        System.out.printf("  %-12s %-20s %22s%n", "precisão", "célula", "atualizações que trocam de célula");
        for (int p = 5; p <= 8; p++) {
            int changes = 0;
            for (int i = 0; i < drivers.size(); i++) {
                if (!Geohash.encode(drivers.get(i).lat(), drivers.get(i).lon(), p).equals(Geohash.encode(moved.get(i).lat(), moved.get(i).lon(), p))) changes++;
            }
            double[] s = Geohash.cellSizeMeters(p, PAULISTA_LAT);
            System.out.printf("  %-12d %-20s %21.1f%%%n", p, size(s[0]) + " × " + size(s[1]), 100.0 * changes / drivers.size());
        }
        GeohashIndex gh = new GeohashIndex();
        QuadTree qt = new QuadTree(MIN_LAT, MAX_LAT, MIN_LON, MAX_LON, 64);
        for (Geo.Point d : drivers) {
            gh.add(d);
            qt.insert(d);
        }
        double ghMs = timeMs(5, () -> {
            for (Geo.Point m : moved) gh.move(m);
            for (Geo.Point d : drivers) gh.move(d);
            return 0;
        }) / 2;
        double qtMs = timeMs(5, () -> {
            for (int i = 0; i < drivers.size(); i++) qt.move(drivers.get(i), moved.get(i));
            for (int i = 0; i < drivers.size(); i++) qt.move(moved.get(i), drivers.get(i));
            return 0;
        }) / 2;
        System.out.printf("  20 mil atualizações (4 s de carga real, 5 mil por segundo): índice por geohash %.1f ms · quadtree %.1f ms%n", ghMs, qtMs);
        Map<String, Integer> shards5 = gh.countByPrefix(5);
        int max5 = shards5.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        Map<String, Integer> shards4 = gh.countByPrefix(4);
        System.out.printf("  sharding por prefixo de 4 caracteres: %d shards; o maior tem %.0f%% dos motoristas%n", shards4.size(),
                100.0 * shards4.values().stream().mapToInt(Integer::intValue).max().orElse(0) / drivers.size());
        System.out.printf("  sharding por prefixo de 5 caracteres: %d shards; o maior tem %.0f%% (%s motoristas), a média é %s%n", shards5.size(),
                100.0 * max5 / drivers.size(), fmt(max5), fmt(drivers.size() / shards5.size()));
        System.out.println("  » Com células de ~150 m, quase um terço das atualizações troca de célula; com 35 m × 19 m, todas: o índice precisa aguentar escrita constante.");
        System.out.println("  » Por isso esses índices ficam em memória (Redis, serviço próprio), e a posição não vai para o banco a cada 4 s.");
        System.out.println("  » Sharding por região herda a densidade da cidade: o shard do centro é o quente. Divida o centro mais fino.");
    }

    // ---------- helpers ----------

    /** Cidade sintética: 75% em seis bairros (gaussianas), 25% uniforme. Determinística. */
    static List<Geo.Point> city(int n, long seed) {
        Random rnd = new Random(seed);
        List<Geo.Point> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            double lat, lon;
            if (rnd.nextDouble() < 0.75) {
                double[] h = HOODS[rnd.nextInt(HOODS.length)];
                lat = h[0] + rnd.nextGaussian() * h[2];
                lon = h[1] + rnd.nextGaussian() * h[2];
            } else {
                lat = MIN_LAT + rnd.nextDouble() * (MAX_LAT - MIN_LAT);
                lon = MIN_LON + rnd.nextDouble() * (MAX_LON - MIN_LON);
            }
            lat = Math.max(MIN_LAT, Math.min(MAX_LAT - 1e-9, lat));
            lon = Math.max(MIN_LON, Math.min(MAX_LON - 1e-9, lon));
            out.add(new Geo.Point(i, lat, lon));
        }
        return out;
    }

    static double exactKth(List<Geo.Point> pts, double lat, double lon, int k) {
        double[] d = pts.stream().mapToDouble(p -> Geo.distance(lat, lon, p.lat(), p.lon())).sorted().limit(k).toArray();
        return d[k - 1];
    }

    static double kth(List<Geo.Point> pts, double[] where) {
        return pts.stream().mapToDouble(p -> Geo.distance(where[0], where[1], p.lat(), p.lon())).max().orElse(0);
    }

    static double timeMs(int reps, java.util.function.IntSupplier work) {
        for (int i = 0; i < Math.max(3, reps / 5); i++) work.getAsInt();     // aquece a JIT
        long t = System.nanoTime();
        int sink = 0;
        for (int i = 0; i < reps; i++) sink += work.getAsInt();
        if (sink == Integer.MIN_VALUE) System.out.print("");
        return (System.nanoTime() - t) / 1e6 / reps;
    }

    static void row(String label, int cells, long examined, int found, double ms) {
        System.out.printf("  %-34s %8d %12s %12s %12.3f%n", label, cells, fmt(examined), fmt(found), ms);
    }

    static double area(double[] wh) {
        return wh[0] * wh[1];
    }

    static String size(double m) {
        return m >= 1000 ? String.format("%.1f km", m / 1000) : m >= 1 ? String.format("%.0f m", m) : String.format("%.0f cm", m * 100);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
