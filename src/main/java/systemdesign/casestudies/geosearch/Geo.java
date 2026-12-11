package systemdesign.casestudies.geosearch;

/**
 * Pontos na Terra e a distância entre eles.
 *
 * Latitude e longitude são ângulos, não coordenadas planas: um grau de latitude vale ~111 km em
 * qualquer lugar, mas um grau de longitude vale 111 km × cos(latitude) (em São Paulo, ~102 km).
 * Por isso a distância de verdade usa a fórmula de haversine, sobre uma esfera de raio 6.371 km.
 */
final class Geo {

    static final double EARTH_RADIUS_M = 6_371_000;
    static final double METERS_PER_DEGREE_LAT = Math.PI * EARTH_RADIUS_M / 180;

    /** Um ponto de interesse: restaurante, motorista, loja. */
    record Point(int id, double lat, double lon) {
    }

    private Geo() {
    }

    /** Distância em metros entre dois pontos (haversine). */
    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    static double metersPerDegreeLon(double lat) {
        return METERS_PER_DEGREE_LAT * Math.cos(Math.toRadians(lat));
    }

    /** Caixa {minLat, maxLat, minLon, maxLon} que contém o círculo de raio {@code r} metros. */
    static double[] boundingBox(double lat, double lon, double r) {
        double dLat = r / METERS_PER_DEGREE_LAT, dLon = r / metersPerDegreeLon(lat);
        return new double[]{lat - dLat, lat + dLat, lon - dLon, lon + dLon};
    }

    /** Menor distância (aproximada, em metros) de um ponto até um retângulo em graus; 0 se estiver dentro. */
    static double distanceToBox(double lat, double lon, double minLat, double maxLat, double minLon, double maxLon) {
        double cLat = Math.max(minLat, Math.min(lat, maxLat));
        double cLon = Math.max(minLon, Math.min(lon, maxLon));
        return distance(lat, lon, cLat, cLon);
    }
}
