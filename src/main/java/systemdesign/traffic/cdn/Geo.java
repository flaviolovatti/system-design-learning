package systemdesign.traffic.cdn;

import java.util.List;

/**
 * Modelo de latência: usuários em seis regiões e uma origem na Virgínia (EUA).
 *
 * Os RTTs são PREMISSAS da demo, na ordem de grandeza de medições públicas entre essas regiões,
 * não medições desta máquina. O que a demo calcula é a consequência delas.
 *
 *  - Conexão nova: TCP (1 RTT) + TLS 1.3 (1 RTT) + o pedido (1 RTT) = 3 RTTs até quem responde.
 *  - Conexão reaproveitada: só o pedido, 1 RTT.
 *  - Sem CDN, quem responde é a origem, longe. Com CDN, é o PoP, perto (12 ms de RTT).
 *  - Num miss, o PoP vai à origem por uma conexão que ele já mantém aberta: 1 RTT a mais.
 */
final class Geo {

    record Region(String name, double rttToOriginMs) {
    }

    static final List<Region> REGIONS = List.of(
            new Region("Virgínia (origem)", 8),
            new Region("São Paulo", 120),
            new Region("Frankfurt", 90),
            new Region("Mumbai", 190),
            new Region("Tóquio", 150),
            new Region("Sydney", 200));

    static final double RTT_TO_POP_MS = 12;
    static final double ORIGIN_WORK_MS = 20;
    static final double EDGE_WORK_MS = 2;

    private Geo() {
    }

    static double noCdn(Region r, boolean newConnection) {
        return (newConnection ? 3 : 1) * r.rttToOriginMs() + ORIGIN_WORK_MS;
    }

    static double cdnHit(boolean newConnection) {
        return (newConnection ? 3 : 1) * RTT_TO_POP_MS + EDGE_WORK_MS;
    }

    static double cdnMiss(Region r, boolean newConnection) {
        return (newConnection ? 3 : 1) * RTT_TO_POP_MS + r.rttToOriginMs() + ORIGIN_WORK_MS;
    }
}
