package systemdesign.casestudies.geosearch;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Geohash: transforma (latitude, longitude) num texto em que PREFIXO COMUM = CÉLULA COMUM.
 *
 * Como funciona:
 *  1. Divide o intervalo de longitude ao meio: ponto à direita → bit 1, à esquerda → bit 0.
 *  2. Divide o de latitude ao meio do mesmo jeito. Alterna longitude, latitude, longitude...
 *  3. A cada 5 bits, um caractere em base32 (0-9 e b-z, sem a, i, l, o).
 *
 * Cada caractere a mais divide a célula em 32. Com 6 caracteres, a célula tem ~1,2 km × 0,6 km;
 * com 7, ~153 m × 153 m. Pontos com o mesmo prefixo estão na mesma célula, então uma busca por
 * região vira uma busca por prefixo, que qualquer índice ordenado (B-tree, sorted set) faz bem.
 *
 * Cuidado: o contrário não vale. Dois pontos a 1 metro de distância, um de cada lado de uma
 * borda, podem ter prefixos completamente diferentes. Por isso a busca sempre olha as vizinhas.
 */
final class Geohash {

    static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

    private Geohash() {
    }

    static String encode(double lat, double lon, int precision) {
        double minLat = -90, maxLat = 90, minLon = -180, maxLon = 180;
        StringBuilder sb = new StringBuilder(precision);
        boolean evenBit = true;           // começa pela longitude
        int bit = 0, ch = 0;
        while (sb.length() < precision) {
            if (evenBit) {
                double mid = (minLon + maxLon) / 2;
                if (lon >= mid) { ch = (ch << 1) | 1; minLon = mid; } else { ch <<= 1; maxLon = mid; }
            } else {
                double mid = (minLat + maxLat) / 2;
                if (lat >= mid) { ch = (ch << 1) | 1; minLat = mid; } else { ch <<= 1; maxLat = mid; }
            }
            evenBit = !evenBit;
            if (++bit == 5) {
                sb.append(BASE32.charAt(ch));
                bit = 0;
                ch = 0;
            }
        }
        return sb.toString();
    }

    /** Os bits intercalados do começo de um geohash, para a demo mostrar ("lon lat lon lat ..."). */
    static String bits(String hash) {
        StringBuilder sb = new StringBuilder();
        for (char c : hash.toCharArray()) {
            int v = BASE32.indexOf(c);
            for (int i = 4; i >= 0; i--) sb.append((v >> i) & 1);
            sb.append(' ');
        }
        return sb.toString().trim();
    }

    /** Retângulo da célula: {minLat, maxLat, minLon, maxLon}. */
    static double[] bounds(String hash) {
        double minLat = -90, maxLat = 90, minLon = -180, maxLon = 180;
        boolean evenBit = true;
        for (char c : hash.toCharArray()) {
            int v = BASE32.indexOf(c);
            for (int i = 4; i >= 0; i--) {
                int b = (v >> i) & 1;
                if (evenBit) {
                    double mid = (minLon + maxLon) / 2;
                    if (b == 1) minLon = mid; else maxLon = mid;
                } else {
                    double mid = (minLat + maxLat) / 2;
                    if (b == 1) minLat = mid; else maxLat = mid;
                }
                evenBit = !evenBit;
            }
        }
        return new double[]{minLat, maxLat, minLon, maxLon};
    }

    /** As 8 vizinhas: centro da célula deslocado de uma célula em cada direção, recodificado. */
    static List<String> neighbors(String hash) {
        double[] b = bounds(hash);
        double h = b[1] - b[0], w = b[3] - b[2], cLat = (b[0] + b[1]) / 2, cLon = (b[2] + b[3]) / 2;
        List<String> out = new ArrayList<>(8);
        for (int dy = 1; dy >= -1; dy--) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                out.add(encode(cLat + dy * h, cLon + dx * w, hash.length()));
            }
        }
        return out;
    }

    /** Largura e altura da célula, em metros, na latitude dada. */
    static double[] cellSizeMeters(int precision, double lat) {
        double[] b = bounds(encode(lat, 0, precision));
        return new double[]{(b[3] - b[2]) * Geo.metersPerDegreeLon(lat), (b[1] - b[0]) * Geo.METERS_PER_DEGREE_LAT};
    }

    /** Maior precisão cujas células têm pelo menos {@code r} metros nos dois lados: aí a célula + 8 vizinhas cobrem o círculo. */
    static int precisionFor(double r, double lat) {
        for (int p = 12; p >= 1; p--) {
            double[] s = cellSizeMeters(p, lat);
            if (s[0] >= r && s[1] >= r) return p;
        }
        return 1;
    }

    /** Todas as células de precisão p que tocam a caixa do círculo (a cobertura geral, para qualquer precisão). */
    static Set<String> cover(double lat, double lon, double r, int precision) {
        double[] box = Geo.boundingBox(lat, lon, r);
        double[] cell = bounds(encode(lat, lon, precision));
        double h = cell[1] - cell[0], w = cell[3] - cell[2];
        Set<String> out = new LinkedHashSet<>();
        for (double la = box[0]; la < box[1] + h; la += h) {
            for (double lo = box[2]; lo < box[3] + w; lo += w) {
                out.add(encode(Math.min(la, box[1]), Math.min(lo, box[3]), precision));
            }
        }
        return out;
    }
}
