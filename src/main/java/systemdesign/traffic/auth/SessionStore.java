package systemdesign.traffic.auth;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Store de sessões compartilhado (o papel do Redis): id opaco → dados da sessão.
 *
 * Toda requisição autenticada por sessão consulta este store, então ele vira uma dependência
 * crítica: a latência dele soma em cada requisição e, se ele cai, ninguém está logado.
 * A latência é um modelo declarado: 0,3 ms de base + exponencial de média 0,2 ms, e 1% das
 * consultas pega uma cauda de 5 a 25 ms (pausa, rede, vizinho barulhento).
 *
 * {@link LocalCache} é o cache em memória de cada servidor de aplicação, com TTL: corta consultas,
 * mas uma sessão revogada continua valendo nele até o TTL vencer.
 */
final class SessionStore {

    record Session(String userId, long createdAt) {
    }

    private static final SecureRandom IDS = new SecureRandom();
    private final Map<String, Session> sessions = new HashMap<>();
    private final Random lat;
    long reads;
    boolean up = true;

    SessionStore(long seed) {
        this.lat = new Random(seed);
    }

    /** Id aleatório de 32 bytes, em base64url: 43 caracteres sem significado nenhum. */
    String create(String userId, long now) {
        byte[] b = new byte[32];
        IDS.nextBytes(b);
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        sessions.put(id, new Session(userId, now));
        return id;
    }

    void delete(String id) {
        sessions.remove(id);
    }

    /** Consulta remota: devolve a sessão (ou null) e soma a latência em {@code latencyOut[0]}. */
    Session get(String id, double[] latencyOut) {
        reads++;
        latencyOut[0] += latencyMs();
        if (!up) throw new IllegalStateException("store fora do ar");
        return sessions.get(id);
    }

    double latencyMs() {
        double ms = 0.3 + -Math.log(1 - lat.nextDouble()) * 0.2;
        if (lat.nextDouble() < 0.01) ms += 5 + lat.nextDouble() * 20;
        return ms;
    }

    int size() {
        return sessions.size();
    }

    /** Cache local de um servidor de aplicação, com TTL em segundos. */
    static final class LocalCache {
        private record Item(Session s, long until) {
        }

        private final Map<String, Item> items = new HashMap<>();
        private final long ttl;
        long hits, misses;

        LocalCache(long ttlSec) {
            this.ttl = ttlSec;
        }

        Session get(String id, long now) {
            Item it = items.get(id);
            if (it != null && now < it.until()) {
                hits++;
                return it.s();
            }
            misses++;
            return null;
        }

        void put(String id, Session s, long now) {
            items.put(id, new Item(s, now + ttl));
        }
    }
}
