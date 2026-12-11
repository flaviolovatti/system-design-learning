package systemdesign.partitioning.quorum;

import systemdesign.partitioning.consistenthashing.ConsistentHashRing;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Coordenador de um armazenamento replicado sem líder, no estilo Dynamo / Cassandra.
 *
 *  - Cada chave vive em N réplicas: os N primeiros nós distintos no anel de consistent
 *    hashing a partir do hash da chave (a "lista de preferência" do exemplo 04).
 *  - Escrita: manda para as N; dá certo quando W confirmam.
 *  - Leitura: pergunta às réplicas; responde quando R responderam, com a versão mais nova.
 *
 *  Se R + W > N, todo conjunto de R réplicas lidas tem pelo menos uma das W que confirmaram
 *  a última escrita (princípio da casa dos pombos). Então a leitura sempre vê a escrita mais
 *  recente CONFIRMADA. Se R + W ≤ N, isso não é garantido: leitura velha é possível.
 *
 *  READ REPAIR: se alguma réplica que respondeu tinha uma versão velha, o coordenador grava
 *  a nova nela. As réplicas convergem com o próprio tráfego de leitura.
 *
 *  SLOPPY QUORUM + HINTED HANDOFF: se uma réplica da lista está fora, a escrita vai para o
 *  próximo nó saudável do anel, com uma "dica" dizendo para quem ela era. Quando a réplica
 *  original volta, o substituto entrega a escrita. Aumenta a disponibilidade de escrita, mas
 *  uma leitura logo depois pode não achar o valor nas N réplicas "oficiais".
 *
 * Simplificação: as chamadas às réplicas são síncronas e instantâneas. Latência e atraso de
 * propagação são estudados à parte em {@link QuorumMath}.
 */
public final class QuorumStore {

    public record Config(int n, int r, int w, boolean sloppy, boolean readRepair) {}

    public record WriteResult(boolean ok, List<String> acked, List<String> hintedTo) {}

    public record ReadResult(boolean ok, Versioned value, Map<String, Versioned> responses, List<String> repaired) {}

    private final Config cfg;
    private final ConsistentHashRing ring;
    private final Map<String, Replica> replicas = new LinkedHashMap<>();
    private final Consumer<String> log;

    public QuorumStore(Config cfg, ConsistentHashRing ring, List<Replica> nodes, Consumer<String> log) {
        if (cfg.r() > cfg.n() || cfg.w() > cfg.n()) throw new IllegalArgumentException("R e W não podem passar de N");
        this.cfg = cfg;
        this.ring = ring;
        this.log = log;
        for (Replica r : nodes) replicas.put(r.id(), r);
    }

    /** As N réplicas "oficiais" da chave. */
    public List<String> preferenceList(String key) {
        return ring.nodesFor(key, cfg.n());
    }

    public WriteResult put(String key, String value, long timestamp, String writer) {
        Versioned v = new Versioned(value, timestamp, writer);
        List<String> prefs = preferenceList(key);
        List<String> acked = new ArrayList<>(), hintedTo = new ArrayList<>();
        List<String> down = new ArrayList<>();

        for (String id : prefs) {                                   // 1. manda para as N oficiais
            Replica r = replicas.get(id);
            if (r.isUp()) {
                r.write(key, v);
                acked.add(id);
            } else {
                down.add(id);
            }
        }
        if (cfg.sloppy() && !down.isEmpty()) {                      // 2. sloppy: substitutos com dica
            Iterator<String> fallback = ring.nodesFor(key, replicas.size()).stream()
                    .filter(id -> !prefs.contains(id) && replicas.get(id).isUp()).iterator();
            for (String target : down) {
                if (!fallback.hasNext()) break;
                Replica sub = replicas.get(fallback.next());
                sub.write(key, v);
                sub.addHint(new Replica.Hint(target, key, v));
                hintedTo.add(sub.id() + "(p/ " + target + ")");
            }
        }
        boolean ok = acked.size() + hintedTo.size() >= cfg.w();    // 3. quórum de escrita
        log.accept(String.format("put(%s=%s) → réplicas %s · confirmaram %s%s → %s",
                key, value, prefs, acked, hintedTo.isEmpty() ? "" : " + dicas " + hintedTo,
                ok ? "OK (W=" + cfg.w() + ")" : "FALHOU: só " + (acked.size() + hintedTo.size()) + " de W=" + cfg.w()));
        return new WriteResult(ok, acked, hintedTo);
    }

    /** Lê perguntando às réplicas na ordem da lista de preferência. */
    public ReadResult get(String key) {
        return get(key, preferenceList(key));
    }

    /**
     * Lê usando as réplicas em {@code order} (as primeiras R que estiverem de pé respondem).
     * A ordem simula quais respondem mais rápido.
     */
    public ReadResult get(String key, List<String> order) {
        Map<String, Versioned> responses = new LinkedHashMap<>();
        for (String id : order) {
            if (responses.size() == cfg.r()) break;
            Replica r = replicas.get(id);
            if (r.isUp()) responses.put(id, r.read(key));          // pode ser null (não tem a chave)
        }
        if (responses.size() < cfg.r()) {
            log.accept(String.format("get(%s) → só %d de R=%d réplicas responderam → FALHOU", key, responses.size(), cfg.r()));
            return new ReadResult(false, null, responses, List.of());
        }
        Versioned newest = null;                                    // a versão mais nova entre as R
        for (Versioned v : responses.values()) if (v != null && v.newerThan(newest)) newest = v;

        List<String> repaired = new ArrayList<>();
        if (cfg.readRepair() && newest != null) {                   // read repair
            for (Map.Entry<String, Versioned> e : responses.entrySet()) {
                if (newest.newerThan(e.getValue())) {
                    replicas.get(e.getKey()).write(key, newest);
                    repaired.add(e.getKey());
                }
            }
        }
        log.accept(String.format("get(%s) → respostas %s → %s%s", key, responses, newest,
                repaired.isEmpty() ? "" : " · read repair em " + repaired));
        return new ReadResult(true, newest, responses, repaired);
    }

    /** Entrega as dicas cujo destino voltou. */
    public int handoff() {
        int delivered = 0;
        for (Replica holder : replicas.values()) {
            Iterator<Replica.Hint> it = holder.hints().iterator();
            while (it.hasNext()) {
                Replica.Hint h = it.next();
                Replica target = replicas.get(h.target());
                if (target.isUp()) {
                    target.write(h.key(), h.value());
                    it.remove();
                    delivered++;
                    log.accept(String.format("handoff: %s entrega %s=%s para %s", holder, h.key(), h.value(), target));
                }
            }
        }
        return delivered;
    }

    public Replica replica(String id) {
        return replicas.get(id);
    }

    public Config config() {
        return cfg;
    }
}
