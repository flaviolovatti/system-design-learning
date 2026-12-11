package systemdesign.partitioning.coordination;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;

/**
 * Um serviço de coordenação no estilo ZooKeeper: árvore de znodes, versões, nós efêmeros e
 * sequenciais, sessões com timeout e watches de disparo único.
 *
 * Replicação simplificada: todas as escritas passam pelo líder, que as ordena (zxid) e as aplica; a
 * operação resolvida vai para um log que cada seguidor aplica com um atraso próprio. Na vida real o
 * líder só responde depois de uma maioria gravar a operação (Zab no ZooKeeper, Raft no etcd, como no
 * exemplo 11); aqui o que importa é a ordem única e o atraso de cada seguidor.
 *
 * Leituras: do líder (sempre atual) ou de um seguidor (pode estar atrás). {@link #sync} faz o seguidor
 * alcançar o líder antes de ler.
 */
final class CoordinationService {

    static final class CoordinationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CoordinationException(String msg) {
            super(msg);
        }
    }

    enum EventType { CREATED, DELETED, DATA_CHANGED, CHILDREN_CHANGED }

    record WatchEvent(EventType type, String path) {
    }

    /** Sessão de um cliente: viva enquanto chegarem pings a cada menos de {@code timeoutMs}. */
    final class Session {
        final long id;
        final String owner;
        final long timeoutMs;
        long lastHeard;
        boolean expired;
        Runnable onExpired = () -> { };

        Session(long id, String owner, long timeoutMs) {
            this.id = id;
            this.owner = owner;
            this.timeoutMs = timeoutMs;
            this.lastHeard = clock.now();
        }

        void ping() {
            if (!expired) lastHeard = clock.now();
        }
    }

    /** Um seguidor: aplica o log com atraso. */
    private static final class Follower {
        final ZkTree tree = new ZkTree();
        final List<Long> visibleAt = new ArrayList<>();   // por entrada do log
        int applied;
    }

    final Clock clock;
    private final Random rng;
    private final ZkTree leader = new ZkTree();
    private final List<ZkTree.Op> log = new ArrayList<>();
    private final List<Follower> followers = new ArrayList<>();
    private final Map<String, List<Consumer<WatchEvent>>> dataWatches = new HashMap<>();
    private final Map<String, List<Consumer<WatchEvent>>> childWatches = new HashMap<>();
    private final Map<Long, Session> sessions = new HashMap<>();
    private long nextSession = 0x1000;
    /** Latência de uma notificação até o cliente. */
    long notifyLatencyMs = 2;
    /** Atraso de cada seguidor para cada entrada do log (ms). */
    java.util.function.LongSupplier followerLag = () -> 0;

    // métricas
    long writes, notifications, reads, expirations;

    CoordinationService(Clock clock, int followers, long seed) {
        this.clock = clock;
        this.rng = new Random(seed);
        for (int i = 0; i < followers; i++) this.followers.add(new Follower());
        scheduleExpiryCheck();
    }

    Random rng() {
        return rng;
    }

    // ---------- sessões ----------

    Session connect(String owner, long timeoutMs) {
        Session s = new Session(nextSession++, owner, timeoutMs);
        sessions.put(s.id, s);
        return s;
    }

    private void scheduleExpiryCheck() {
        clock.after(100, () -> {
            for (Session s : new ArrayList<>(sessions.values())) {
                if (!s.expired && clock.now() - s.lastHeard > s.timeoutMs) expire(s);
            }
            scheduleExpiryCheck();
        });
    }

    /** O servidor desiste da sessão: apaga os nós efêmeros dela (cada remoção é uma escrita). */
    void expire(Session s) {
        if (s.expired) return;
        s.expired = true;
        expirations++;
        List<String> owned = new ArrayList<>();
        leader.nodes.forEach((p, z) -> { if (z.ephemeralOwner == s.id) owned.add(p); });
        for (String p : owned) commitDelete(p);
        sessions.remove(s.id);
        s.onExpired.run();
    }

    // ---------- escritas (sempre pelo líder) ----------

    String create(Session s, String path, String data, boolean ephemeral, boolean sequential) {
        if (s != null && s.expired) throw new CoordinationException("SESSION_EXPIRED");
        String parent = ZkTree.parent(path);
        ZkTree.Znode p = leader.nodes.get(parent);
        if (p == null) throw new CoordinationException("NO_NODE " + parent);
        String actual = sequential ? path + String.format("%010d", p.cseq) : path;
        if (leader.nodes.containsKey(actual)) throw new CoordinationException("NODE_EXISTS " + actual);
        commit(new ZkTree.Create(leader.lastZxid + 1, actual, data, ephemeral && s != null ? s.id : 0));
        fire(dataWatches, actual, EventType.CREATED);
        fire(childWatches, parent, EventType.CHILDREN_CHANGED);
        return actual;
    }

    /** Escrita condicional: só grava se a versão atual for {@code expectedVersion} (-1 = qualquer). */
    int setData(String path, String data, int expectedVersion) {
        ZkTree.Znode z = leader.nodes.get(path);
        if (z == null) throw new CoordinationException("NO_NODE " + path);
        if (expectedVersion != -1 && z.version != expectedVersion)
            throw new CoordinationException("BAD_VERSION: esperava " + expectedVersion + ", está em " + z.version);
        commit(new ZkTree.SetData(leader.lastZxid + 1, path, data));
        fire(dataWatches, path, EventType.DATA_CHANGED);
        return leader.nodes.get(path).version;
    }

    void delete(String path, int expectedVersion) {
        ZkTree.Znode z = leader.nodes.get(path);
        if (z == null) throw new CoordinationException("NO_NODE " + path);
        if (expectedVersion != -1 && z.version != expectedVersion) throw new CoordinationException("BAD_VERSION");
        commitDelete(path);
    }

    private void commitDelete(String path) {
        commit(new ZkTree.Delete(leader.lastZxid + 1, path));
        fire(dataWatches, path, EventType.DELETED);
        fire(childWatches, ZkTree.parent(path), EventType.CHILDREN_CHANGED);
    }

    private void commit(ZkTree.Op op) {
        writes++;
        leader.apply(op);
        log.add(op);
        for (Follower f : followers) f.visibleAt.add(clock.now() + followerLag.getAsLong());
    }

    // ---------- leituras e watches ----------

    ZkTree.Znode get(String path, Consumer<WatchEvent> watch) {
        reads++;
        ZkTree.Znode z = leader.nodes.get(path);
        if (z != null && watch != null) register(dataWatches, path, watch);
        return z == null ? null : z.copy();
    }

    boolean exists(String path, Consumer<WatchEvent> watch) {
        reads++;
        if (watch != null) register(dataWatches, path, watch);
        return leader.nodes.containsKey(path);
    }

    List<String> children(String path, Consumer<WatchEvent> watch) {
        reads++;
        if (watch != null) register(childWatches, path, watch);
        return leader.children(path);
    }

    /** Leitura servida por um seguidor: o estado que ele já aplicou até agora. */
    ZkTree.Znode readFromFollower(int f, String path) {
        reads++;
        Follower fo = followers.get(f);
        catchUp(fo, clock.now());
        ZkTree.Znode z = fo.tree.nodes.get(path);
        return z == null ? null : z.copy();
    }

    /** Quanto tempo o seguidor ainda precisa para alcançar o líder (o custo de um sync antes de ler). */
    long syncDelay(int f) {
        Follower fo = followers.get(f);
        long latest = fo.visibleAt.isEmpty() ? clock.now() : fo.visibleAt.stream().skip(fo.applied).mapToLong(Long::longValue).max().orElse(clock.now());
        return Math.max(0, latest - clock.now());
    }

    /** Aplica tudo o que o seguidor já recebeu até {@code t}, em ordem (não pula entradas). */
    private void catchUp(Follower fo, long t) {
        while (fo.applied < log.size() && fo.visibleAt.get(fo.applied) <= t) {
            fo.tree.apply(log.get(fo.applied));
            fo.applied++;
        }
    }

    long followerZxid(int f) {
        Follower fo = followers.get(f);
        catchUp(fo, clock.now());
        return fo.tree.lastZxid;
    }

    private void register(Map<String, List<Consumer<WatchEvent>>> m, String path, Consumer<WatchEvent> w) {
        m.computeIfAbsent(path, k -> new ArrayList<>()).add(w);
    }

    /** Watches disparam UMA vez: são removidos ao disparar, e o cliente precisa registrar de novo. */
    private void fire(Map<String, List<Consumer<WatchEvent>>> m, String path, EventType type) {
        List<Consumer<WatchEvent>> ws = m.remove(path);
        if (ws == null) return;
        WatchEvent ev = new WatchEvent(type, path);
        for (Consumer<WatchEvent> w : ws) {
            notifications++;
            clock.after(notifyLatencyMs, () -> w.accept(ev));
        }
    }

    // ---------- inspeção ----------

    ZkTree.Znode peek(String path) {
        ZkTree.Znode z = leader.nodes.get(path);
        return z == null ? null : z.copy();
    }

    List<String> peekChildren(String path) {
        return leader.children(path);
    }

    long lastZxid() {
        return leader.lastZxid;
    }

    Map<String, ZkTree.Znode> snapshot() {
        Map<String, ZkTree.Znode> out = new java.util.TreeMap<>();
        leader.nodes.forEach((k, v) -> out.put(k, v.copy()));
        return out;
    }
}
