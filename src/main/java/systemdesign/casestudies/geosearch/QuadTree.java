package systemdesign.casestudies.geosearch;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Quadtree: uma célula com mais de {@code capacity} pontos se divide em 4 (NO, NE, SO, SE).
 *
 * Diferente do geohash, que tem células do mesmo tamanho em toda parte, a quadtree se adapta à
 * densidade: no centro da cidade as células ficam pequenas e profundas; no campo, uma célula
 * enorme guarda poucos pontos. Toda célula folha tem no máximo {@code capacity} pontos, então
 * uma consulta examina mais ou menos o mesmo número de pontos em qualquer lugar.
 *
 * Coordenadas em graus, tratadas como plano (bom o bastante para uma cidade). As distâncias
 * finais usam haversine.
 */
final class QuadTree {

    record Result(List<Geo.Point> points, int nodesVisited, long examined) {
    }

    private final int capacity;
    private final int maxDepth;
    private final Node root;

    final class Node {
        final double minLat, maxLat, minLon, maxLon;
        final int depth;
        List<Geo.Point> points = new ArrayList<>();
        Node[] children;

        Node(double minLat, double maxLat, double minLon, double maxLon, int depth) {
            this.minLat = minLat;
            this.maxLat = maxLat;
            this.minLon = minLon;
            this.maxLon = maxLon;
            this.depth = depth;
        }

        boolean contains(double lat, double lon) {
            return lat >= minLat && lat < maxLat && lon >= minLon && lon < maxLon;
        }

        void insert(Geo.Point p) {
            if (children != null) {
                child(p).insert(p);
                return;
            }
            points.add(p);
            if (points.size() > capacity && depth < maxDepth) split();
        }

        boolean remove(Geo.Point p) {
            if (children != null) return child(p).remove(p);
            return points.removeIf(q -> q.id() == p.id());
        }

        private Node child(Geo.Point p) {
            double midLat = (minLat + maxLat) / 2, midLon = (minLon + maxLon) / 2;
            int i = (p.lat() >= midLat ? 0 : 2) + (p.lon() >= midLon ? 1 : 0);
            return children[i];
        }

        private void split() {
            double midLat = (minLat + maxLat) / 2, midLon = (minLon + maxLon) / 2;
            children = new Node[]{
                    new Node(midLat, maxLat, minLon, midLon, depth + 1), new Node(midLat, maxLat, midLon, maxLon, depth + 1),
                    new Node(minLat, midLat, minLon, midLon, depth + 1), new Node(minLat, midLat, midLon, maxLon, depth + 1)};
            List<Geo.Point> old = points;
            points = null;
            for (Geo.Point q : old) child(q).insert(q);
        }
    }

    QuadTree(double minLat, double maxLat, double minLon, double maxLon, int capacity) {
        this.capacity = capacity;
        this.maxDepth = 24;
        this.root = new Node(minLat, maxLat, minLon, maxLon, 0);
    }

    void insert(Geo.Point p) {
        root.insert(p);
    }

    /** Mover = remover da folha antiga e inserir de novo (pode dividir células). */
    void move(Geo.Point old, Geo.Point now) {
        root.remove(old);
        root.insert(now);
    }

    /** Todos os pontos num raio: desce só nos nós cuja caixa chega a menos de r do centro. */
    Result radius(double lat, double lon, double r) {
        List<Geo.Point> out = new ArrayList<>();
        int[] visited = {0};
        long[] examined = {0};
        visit(root, lat, lon, r, out, visited, examined);
        return new Result(out, visited[0], examined[0]);
    }

    private void visit(Node n, double lat, double lon, double r, List<Geo.Point> out, int[] visited, long[] examined) {
        if (Geo.distanceToBox(lat, lon, n.minLat, n.maxLat, n.minLon, n.maxLon) > r) return;
        visited[0]++;
        if (n.children != null) {
            for (Node c : n.children) visit(c, lat, lon, r, out, visited, examined);
            return;
        }
        for (Geo.Point p : n.points) {
            examined[0]++;
            if (Geo.distance(lat, lon, p.lat(), p.lon()) <= r) out.add(p);
        }
    }

    /** k mais próximos, best-first: sempre abre o nó (ou ponto) mais perto ainda não aberto. */
    Result nearest(double lat, double lon, int k) {
        record Item(double dist, Node node, Geo.Point point) {
        }
        PriorityQueue<Item> pq = new PriorityQueue<>(Comparator.comparingDouble(Item::dist));
        pq.add(new Item(0, root, null));
        List<Geo.Point> out = new ArrayList<>();
        int visited = 0;
        long examined = 0;
        while (!pq.isEmpty() && out.size() < k) {
            Item it = pq.poll();
            if (it.point() != null) {
                out.add(it.point());
                continue;
            }
            visited++;
            Node n = it.node();
            if (n.children != null) {
                for (Node c : n.children) pq.add(new Item(Geo.distanceToBox(lat, lon, c.minLat, c.maxLat, c.minLon, c.maxLon), c, null));
            } else {
                for (Geo.Point p : n.points) {
                    examined++;
                    pq.add(new Item(Geo.distance(lat, lon, p.lat(), p.lon()), null, p));
                }
            }
        }
        return new Result(out, visited, examined);
    }

    /** Profundidade da folha que contém o ponto, e o tamanho dela em metros. */
    double[] leafAt(double lat, double lon) {
        Node n = root;
        while (n.children != null) {
            double midLat = (n.minLat + n.maxLat) / 2, midLon = (n.minLon + n.maxLon) / 2;
            n = n.children[(lat >= midLat ? 0 : 2) + (lon >= midLon ? 1 : 0)];
        }
        return new double[]{n.depth, (n.maxLon - n.minLon) * Geo.metersPerDegreeLon(lat), (n.maxLat - n.minLat) * Geo.METERS_PER_DEGREE_LAT, n.points.size()};
    }

    int[] stats() {
        int[] s = new int[3];   // folhas, nós totais, profundidade máxima
        count(root, s);
        return s;
    }

    private void count(Node n, int[] s) {
        s[1]++;
        s[2] = Math.max(s[2], n.depth);
        if (n.children == null) s[0]++;
        else for (Node c : n.children) count(c, s);
    }
}
