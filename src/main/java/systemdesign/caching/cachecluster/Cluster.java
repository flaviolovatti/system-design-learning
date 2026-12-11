package systemdesign.caching.cachecluster;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Simulação de N nós de cache (LRU por nó) na frente de um banco, em passos de 10 ms.
 *
 * Cada nó e o banco são filas com capacidade fixa (ops/s). A espera na fila é o excesso acumulado
 * dividido pela capacidade; acima de {@link Params#timeoutMs} o pedido falha. Os clientes roteiam
 * pelo vetor dono[id]; um miss vai ao banco e o valor só fica pronto depois da latência do banco
 * (quem chegar antes também erra e vai ao banco, a menos que haja coalescência).
 */
final class Cluster {

    static final int STEP_MS = 10;

    static final class Params {
        int keys = 1_000_000;
        double zipf = 0.99;
        int nodes = 8;
        int memPerNode = 50_000;          // chaves que cabem em cada nó
        double rate = 100_000;            // pedidos/s
        double nodeCapacity = 25_000;     // ops/s por nó de cache
        double dbCapacity = 15_000;       // consultas/s do banco
        double nodeServiceMs = 0.3;
        double dbServiceMs = 3.0;
        double timeoutMs = 250;
        int ttlMs = Integer.MAX_VALUE;    // sem TTL por padrão
        double ttlJitter = 0;             // ±fração do TTL
        boolean coalesce = false;         // single-flight / lease: espera o primeiro miss
        int clients = 500;
        int hotKey = 500_000;             // a chave que vira viral (fria até então)
        int hotCopies = 8;                // cópias "chave#0..#7" quando a chave está marcada como quente
        long seed = 42;
    }

    /** O que fazer com uma chave marcada como quente pelo detector. */
    enum HotMode { NONE, REPLICAS, L1 }

    final Params p;
    final Zipf zipf;
    final SplittableRandom rnd;
    final int ids;                        // chaves + cópias da chave quente
    int[] owner;
    int nodes;

    // LRU intrusiva por nó, em vetores indexados pelo id da chave
    final int[] prev, next, readyAt, expireAt;
    final byte[] where;                   // nó que guarda a chave, ou -1
    int[] head, tail, size;
    boolean[] down;                       // nó fora do ar (pedidos vão direto ao banco)

    // filas
    double[] nodeBacklog, nodeArr;
    double dbBacklog, dbArr;

    // tráfego
    double hotShare = 0;                  // fração dos pedidos que vai para a chave viral
    double rateFactor = 1;
    HotMode hotMode = HotMode.NONE;
    HotKeyDetector detector;              // null = sem detecção
    int l1TtlMs = 1000;
    boolean[] warmHas;                    // conteúdo do cluster antigo (aquecimento estilo mcrouter)

    // métricas por segundo
    final List<Sec> secs = new ArrayList<>();
    Sec cur;
    final Hist all = new Hist();
    long dbTotal, reqTotal, hitTotal, errTotal, l1Total, warmTotal, dupTotal;
    long[] nodeReq = new long[16], nodeHit = new long[16];
    boolean measureNodes = false;

    private final List<Event> events = new ArrayList<>();
    int now;

    record Event(int at, Runnable action) {
    }

    static final class Sec {
        long req, hits, db, err, l1, warm, dup;
        long[] node;
        final Hist h = new Hist();

        Sec(int nodes) {
            node = new long[nodes];
        }

        double hitRate() {
            return req == 0 ? 0 : (double) (hits + l1) / req;
        }

        long maxNode() {
            long m = 0;
            for (long x : node) m = Math.max(m, x);
            return m;
        }

        double maxOverAvg(int liveNodes) {
            long sum = 0;
            for (long x : node) sum += x;
            return sum == 0 ? 0 : maxNode() / ((double) sum / liveNodes);
        }
    }

    /** Histograma de latência em passos de 0,05 ms até 1 s. */
    static final class Hist {
        final long[] b = new long[20_001];
        long n;

        void add(double ms) {
            b[(int) Math.min(20_000, ms * 20)]++;
            n++;
        }

        double q(double quantile) {
            if (n == 0) return 0;
            long target = (long) Math.ceil(quantile * n), acc = 0;
            for (int i = 0; i < b.length; i++) {
                acc += b[i];
                if (acc >= target) return i / 20.0;
            }
            return 1000;
        }
    }

    Cluster(Params p, int[] owner) {
        this.p = p;
        this.zipf = new Zipf(p.keys, p.zipf);
        this.rnd = new SplittableRandom(p.seed);
        this.ids = p.keys + p.hotCopies;
        this.owner = owner;
        prev = new int[ids];
        next = new int[ids];
        readyAt = new int[ids];
        expireAt = new int[ids];
        where = new byte[ids];
        Arrays.fill(where, (byte) -1);
        resize(p.nodes);
    }

    /** Nome usado no hash: as cópias da chave quente são "user:500000#r". */
    static String name(Params p, int id) {
        return id < p.keys ? Routing.key(id) : Routing.key(p.hotKey) + "#" + (id - p.keys);
    }

    void resize(int n) {
        int old = head == null ? 0 : head.length;
        nodes = n;
        head = grow(head, n, -1);
        tail = grow(tail, n, -1);
        size = grow(size, n, 0);
        down = down == null ? new boolean[n] : Arrays.copyOf(down, n);
        nodeBacklog = nodeBacklog == null ? new double[n] : Arrays.copyOf(nodeBacklog, n);
        nodeArr = nodeArr == null ? new double[n] : Arrays.copyOf(nodeArr, n);
        if (old > n) throw new IllegalArgumentException("só cresce");
    }

    private static int[] grow(int[] a, int n, int fill) {
        int[] r = a == null ? new int[n] : Arrays.copyOf(a, n);
        for (int i = a == null ? 0 : a.length; i < n; i++) r[i] = fill;
        return r;
    }

    void at(int ms, Runnable action) {
        events.add(new Event(ms, action));
    }

    // ------------------------------------------------------------------ LRU

    void unlink(int id) {
        int n = where[id];
        if (n < 0) return;
        if (prev[id] >= 0) next[prev[id]] = next[id]; else head[n] = next[id];
        if (next[id] >= 0) prev[next[id]] = prev[id]; else tail[n] = prev[id];
        size[n]--;
        where[id] = -1;
    }

    void pushFront(int n, int id) {
        prev[id] = -1;
        next[id] = head[n];
        if (head[n] >= 0) prev[head[n]] = id; else tail[n] = id;
        head[n] = id;
        where[id] = (byte) n;
        size[n]++;
        while (size[n] > p.memPerNode) unlink(tail[n]);   // evicção do menos usado
    }

    void store(int n, int id, int ready) {
        unlink(id);
        pushFront(n, id);
        readyAt[id] = ready;
        expireAt[id] = ttlFrom(ready);
    }

    int ttlFrom(int t) {
        if (p.ttlMs == Integer.MAX_VALUE) return Integer.MAX_VALUE;
        double j = p.ttlJitter == 0 ? 0 : (rnd.nextDouble() * 2 - 1) * p.ttlJitter;
        return t + (int) (p.ttlMs * (1 + j));
    }

    /** Esvazia um nó (reinício ou perda sem réplica). */
    void clear(int n) {
        while (head[n] >= 0) unlink(head[n]);
    }

    /** Pré-carrega as {@code count} chaves mais populares (ids 0..count−1), cada uma no seu dono. */
    void preloadTop(int count) {
        for (int id = count - 1; id >= 0; id--) store(owner[id], id, 0);
    }

    /** Troca o dono das chaves; com {@code migrate} as entradas vão junto (como MIGRATE de slots), senão viram miss. */
    void reroute(int[] newOwner, boolean migrate) {
        if (migrate) {
            for (int n = 0; n < nodes; n++) {
                int id = tail[n];
                while (id >= 0) {                          // do menos para o mais recente: preserva a ordem da LRU
                    int up = prev[id];
                    int to = newOwner[id];
                    if (to != n) {
                        int r = readyAt[id], e = expireAt[id];
                        unlink(id);
                        pushFront(to, id);
                        readyAt[id] = r;
                        expireAt[id] = e;
                    }
                    id = up;
                }
            }
        }
        owner = newOwner;
    }

    /** Cópia do que está no cluster agora (para servir de "cluster quente" a outro). */
    boolean[] snapshot() {
        boolean[] has = new boolean[p.keys];
        for (int id = 0; id < p.keys; id++) has[id] = where[id] >= 0;
        return has;
    }

    // ------------------------------------------------------------------ filas

    double nodeWait(int n, double frac) {
        double q = nodeBacklog[n] + nodeArr[n] - p.nodeCapacity * STEP_MS / 1000.0 * frac;
        return Math.max(0, q) / p.nodeCapacity * 1000;
    }

    double dbWait(double frac) {
        double q = dbBacklog + dbArr - p.dbCapacity * STEP_MS / 1000.0 * frac;
        return Math.max(0, q) / p.dbCapacity * 1000;
    }

    double exp(double mean) {
        return -mean * Math.log(1 - rnd.nextDouble());
    }

    /** Uma ida ao banco: devolve a latência ou −1 se estourou o timeout. */
    double askDb(double frac) {
        double w = dbWait(frac);
        if (w > p.timeoutMs) return -1;
        dbArr++;
        dbTotal++;
        cur.db++;
        return w + exp(p.dbServiceMs);
    }

    // ------------------------------------------------------------------ um pedido

    void request(double frac) {
        int client = rnd.nextInt(p.clients);
        int key = rnd.nextDouble() < hotShare ? p.hotKey : zipf.sample(rnd);
        reqTotal++;
        cur.req++;

        boolean hot = false;
        if (detector != null) hot = detector.observe(client, key, now);
        if (hot && hotMode == HotMode.L1) {
            int exp = detector.l1Get(client, key);
            if (exp > now) {
                l1Total++;
                cur.l1++;
                record(0.01);
                return;
            }
        }

        int id = key;
        if (hot && hotMode == HotMode.REPLICAS && key == p.hotKey) id = p.keys + rnd.nextInt(p.hotCopies);

        int n = owner[id];
        double lat;
        if (down[n]) {                                     // nó fora: o cliente cai direto no banco
            lat = askDb(frac);
            if (lat < 0) {
                error();
                return;
            }
            record(lat);                                   // o cliente já sabe que o nó caiu: vai direto
            return;
        }
        double w = nodeWait(n, frac);
        if (w > p.timeoutMs) {
            error();
            return;
        }
        nodeArr[n]++;
        cur.node[n]++;
        lat = w + exp(p.nodeServiceMs);

        boolean present = where[id] == n && expireAt[id] > now;
        if (measureNodes) nodeReq[n]++;
        if (present && readyAt[id] <= now) {               // hit
            if (measureNodes) nodeHit[n]++;
            hitTotal++;
            cur.hits++;
            unlink(id);
            pushFront(n, id);
            record(lat);
            if (hot && hotMode == HotMode.L1) detector.l1Put(client, key, now + l1TtlMs);
            return;
        }
        if (present && p.coalesce) {                        // alguém já está buscando: espera
            hitTotal++;
            cur.hits++;
            record(lat + (readyAt[id] - now));
            return;
        }
        if (present) {                                      // miss duplicado durante a busca
            dupTotal++;
            cur.dup++;
        }
        if (warmHas != null && warmHas[key]) {              // lê do cluster antigo, não do banco
            warmTotal++;
            cur.warm++;
            double lw = 1.0 + exp(p.nodeServiceMs);
            store(n, id, now + (int) Math.ceil(lw));
            record(lat + lw);
            return;
        }
        double ld = askDb(frac);
        if (ld < 0) {
            if (!present) unlink(id);
            error();
            return;
        }
        if (!present) store(n, id, now + (int) Math.ceil(ld));
        record(lat + ld);
        if (hot && hotMode == HotMode.L1) detector.l1Put(client, key, now + (int) ld + l1TtlMs);
    }

    void record(double ms) {
        all.add(ms);
        cur.h.add(ms);
    }

    void error() {
        errTotal++;
        cur.err++;
    }

    // ------------------------------------------------------------------ laço principal

    void run(int durationMs) {
        events.sort((a, b) -> Integer.compare(a.at, b.at));
        int ev = 0;
        double carry = 0;
        for (now = 0; now < durationMs; now += STEP_MS) {
            if (now % 1000 == 0) {
                cur = new Sec(nodes);
                secs.add(cur);
            }
            while (ev < events.size() && events.get(ev).at <= now) events.get(ev++).action.run();
            if (cur.node.length < nodes) cur.node = Arrays.copyOf(cur.node, nodes);
            carry += p.rate * rateFactor * STEP_MS / 1000.0;
            int count = (int) carry;
            carry -= count;
            int base = now;
            for (int i = 0; i < count; i++) {
                double frac = (double) i / count;
                now = base + (int) (frac * STEP_MS);
                request(frac);
            }
            now = base;
            double nodeCap = p.nodeCapacity * STEP_MS / 1000.0, dbCap = p.dbCapacity * STEP_MS / 1000.0;
            for (int n = 0; n < nodes; n++) {
                nodeBacklog[n] = Math.max(0, nodeBacklog[n] + nodeArr[n] - nodeCap);
                nodeArr[n] = 0;
            }
            dbBacklog = Math.max(0, dbBacklog + dbArr - dbCap);
            dbArr = 0;
        }
    }

    // ------------------------------------------------------------------ resumo

    /** Pico de consultas/s no banco entre os segundos [from, to). */
    long dbPeak(int from, int to) {
        long m = 0;
        for (int s = from; s < Math.min(to, secs.size()); s++) m = Math.max(m, secs.get(s).db);
        return m;
    }

    long dbSum(int from, int to) {
        long m = 0;
        for (int s = from; s < Math.min(to, secs.size()); s++) m += secs.get(s).db;
        return m;
    }

    long errSum(int from, int to) {
        long m = 0;
        for (int s = from; s < Math.min(to, secs.size()); s++) m += secs.get(s).err;
        return m;
    }

    double p99(int from, int to) {
        Hist h = new Hist();
        for (int s = from; s < Math.min(to, secs.size()); s++) {
            long[] b = secs.get(s).h.b;
            for (int i = 0; i < b.length; i++) h.b[i] += b[i];
            h.n += secs.get(s).h.n;
        }
        return h.q(0.99);
    }

    double hitRate(int from, int to) {
        long req = 0, hits = 0;
        for (int s = from; s < Math.min(to, secs.size()); s++) {
            req += secs.get(s).req;
            hits += secs.get(s).hits + secs.get(s).l1;
        }
        return req == 0 ? 0 : (double) hits / req;
    }

    /** Primeiro segundo a partir de {@code from} com taxa de acerto ≥ alvo; −1 se nunca. */
    int firstSecondWithHitRate(int from, double target) {
        for (int s = from; s < secs.size(); s++) if (secs.get(s).hitRate() >= target) return s;
        return -1;
    }
}
