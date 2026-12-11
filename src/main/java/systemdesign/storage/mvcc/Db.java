package systemdesign.storage.mvcc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * Um banco MVCC (multi-version concurrency control) em miniatura, no estilo do PostgreSQL.
 *
 * Um UPDATE não sobrescreve a linha: cria uma VERSÃO nova e marca a antiga como substituída.
 * Cada versão guarda quem a criou (xmin) e quem a substituiu (xmax), ambos ids de transação.
 * Cada transação lê através de um SNAPSHOT: "quais transações já tinham feito commit quando eu
 * comecei a olhar". Assim, leitores nunca esperam escritores, e escritores nunca esperam leitores.
 *
 * Níveis de isolamento (o que muda é QUANDO o snapshot é tirado e o que é checado no commit):
 *  - READ UNCOMMITTED: lê a versão mais nova, mesmo sem commit (o Postgres nem implementa: trata como RC).
 *  - READ COMMITTED: snapshot novo a cada comando. Vê commits feitos no meio da transação.
 *  - REPEATABLE READ (snapshot isolation): um snapshot só, tirado no primeiro comando. Atualizar
 *    uma linha que outra transação mudou depois do snapshot → erro de serialização (first-updater-wins).
 *  - SERIALIZABLE (SSI): snapshot isolation + rastreio de leituras e escritas. Se duas transações
 *    concorrentes leram o que a outra escreveu (um ciclo de dependências rw), a segunda a fazer
 *    commit é abortada. Versão simplificada do algoritmo do Postgres (Cahill, 2008).
 */
public final class Db {

    public enum Level {
        READ_UNCOMMITTED("READ UNCOMMITTED"), READ_COMMITTED("READ COMMITTED"),
        REPEATABLE_READ("REPEATABLE READ"), SERIALIZABLE("SERIALIZABLE");

        final String label;

        Level(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    enum Status { ACTIVE, COMMITTED, ABORTED }

    /** Uma versão de uma linha. {@code xmax = 0}: ninguém a substituiu. */
    public static final class Version {
        final String key;
        final String value;
        final long xmin;
        long xmax;

        Version(String key, String value, long xmin) {
            this.key = key;
            this.value = value;
            this.xmin = xmin;
        }

        public String value() {
            return value;
        }

        @Override
        public String toString() {
            return value + " [xmin " + xmin + ", xmax " + (xmax == 0 ? "—" : xmax) + "]";
        }
    }

    /** O que uma transação enxerga: commits com id menor que {@code xmax} e fora de {@code active}. */
    record Snapshot(long xmax, Set<Long> active) {
        long horizon() {
            return active.stream().mapToLong(Long::longValue).min().orElse(xmax);
        }
    }

    /** Resultado de uma escrita: ok, esperando o lock de outra transação, ou erro de serialização. */
    public record Result(Kind kind, long blocker, String message) {
        public enum Kind { OK, BLOCKED, SERIALIZATION_FAILURE }

        static Result ok() {
            return new Result(Kind.OK, 0, null);
        }

        public boolean ok_() {
            return kind == Kind.OK;
        }
    }

    final Map<String, List<Version>> rows = new TreeMap<>();
    final Map<Long, Status> status = new HashMap<>();
    final Map<String, Long> rowLocks = new HashMap<>();
    final Map<Long, Tx> active = new HashMap<>();
    final List<Tx> committedSerializable = new ArrayList<>();
    long nextXid = 100;
    long clock;
    long vacuumed;

    public Db() {
        status.put(1L, Status.COMMITTED);   // transação "de carga" que criou os dados iniciais
    }

    public void seed(String key, String value) {
        rows.computeIfAbsent(key, k -> new ArrayList<>()).add(new Version(key, value, 1));
    }

    public Tx begin(Level level) {
        Tx t = new Tx(this, nextXid++, level, ++clock);
        status.put(t.xid, Status.ACTIVE);
        active.put(t.xid, t);
        return t;
    }

    Snapshot takeSnapshot(long self) {
        Set<Long> act = new HashSet<>(active.keySet());
        act.remove(self);
        return new Snapshot(nextXid, act);
    }

    /** O efeito da transação {@code xid} é visível para {@code self} com este snapshot? */
    boolean visible(long xid, Snapshot s, long self) {
        if (xid == self) return true;
        return status.get(xid) == Status.COMMITTED && xid < s.xmax() && !s.active().contains(xid);
    }

    /** A regra de visibilidade do MVCC: criada por alguém visível, e não substituída por alguém visível. */
    boolean visible(Version v, Snapshot s, long self) {
        if (!visible(v.xmin, s, self)) return false;
        return v.xmax == 0 || !visible(v.xmax, s, self);
    }

    Version visibleVersion(String key, Snapshot s, long self) {
        List<Version> chain = rows.getOrDefault(key, List.of());
        for (int i = chain.size() - 1; i >= 0; i--) if (visible(chain.get(i), s, self)) return chain.get(i);
        return null;
    }

    /** A versão mais nova que não foi abortada (é a que um UPDATE precisa substituir). */
    Version latest(String key) {
        List<Version> chain = rows.getOrDefault(key, List.of());
        for (int i = chain.size() - 1; i >= 0; i--) if (status.get(chain.get(i).xmin) != Status.ABORTED) return chain.get(i);
        return null;
    }

    // ---------- vacuum ----------

    /** Menor xid que ainda pode estar sendo "visto" por alguém: abaixo dele, versões substituídas são lixo. */
    long horizon() {
        long h = nextXid;
        for (Tx t : active.values()) {
            h = Math.min(h, t.xid);
            if (t.snapshot != null) h = Math.min(h, t.snapshot.horizon());
        }
        return h;
    }

    /** Versão morta: criada por transação abortada, ou substituída por um commit que todo snapshot ativo já vê. */
    boolean dead(Version v) {
        if (status.get(v.xmin) == Status.ABORTED) return true;
        return v.xmax != 0 && status.get(v.xmax) == Status.COMMITTED && v.xmax < horizon();
    }

    /** Remove as versões mortas. Devolve quantas removeu. */
    public int vacuum() {
        int removed = 0;
        for (List<Version> chain : rows.values()) {
            int before = chain.size();
            chain.removeIf(this::dead);
            removed += before - chain.size();
        }
        vacuumed += removed;
        return removed;
    }

    public long totalVersions() {
        return rows.values().stream().mapToLong(List::size).sum();
    }

    public long deadVersions() {
        return rows.values().stream().flatMap(List::stream).filter(this::dead).count();
    }

    /** Versões substituídas (xmax de um commit), removíveis ou não. */
    public long obsoleteVersions() {
        return rows.values().stream().flatMap(List::stream)
                .filter(v -> status.get(v.xmin) == Status.ABORTED || (v.xmax != 0 && status.get(v.xmax) == Status.COMMITTED)).count();
    }

    public List<Version> chain(String key) {
        return List.copyOf(rows.getOrDefault(key, List.of()));
    }

    /** Valor atual "oficial": o último commit. */
    public String committedValue(String key) {
        List<Version> chain = rows.getOrDefault(key, List.of());
        for (int i = chain.size() - 1; i >= 0; i--) {
            Version v = chain.get(i);
            if (status.get(v.xmin) == Status.COMMITTED && (v.xmax == 0 || status.get(v.xmax) != Status.COMMITTED)) return v.value;
        }
        return null;
    }

    public List<String> keys(String prefix) {
        return rows.keySet().stream().filter(k -> k.startsWith(prefix)).toList();
    }

    // ---------- transação ----------

    public static final class Tx {
        final Db db;
        final long xid;
        final Level level;
        final long startedAt;
        long committedAt;
        Snapshot snapshot;
        final Set<String> reads = new HashSet<>();
        final Set<String> writes = new HashSet<>();
        final Set<String> locks = new HashSet<>();

        Tx(Db db, long xid, Level level, long startedAt) {
            this.db = db;
            this.xid = xid;
            this.level = level;
            this.startedAt = startedAt;
        }

        public long xid() {
            return xid;
        }

        /** RC tira um snapshot por comando; RR e SERIALIZABLE, um só, no primeiro comando. */
        private Snapshot statementSnapshot() {
            if (level == Level.READ_COMMITTED || level == Level.READ_UNCOMMITTED) return db.takeSnapshot(xid);
            if (snapshot == null) snapshot = db.takeSnapshot(xid);
            return snapshot;
        }

        public String read(String key) {
            reads.add(key);
            if (level == Level.READ_UNCOMMITTED) {
                Version v = db.latest(key);
                return v == null ? null : v.value;
            }
            Version v = db.visibleVersion(key, statementSnapshot(), xid);
            return v == null ? null : v.value;
        }

        /** Lê várias linhas por prefixo (um "SELECT ... WHERE"): é onde aparecem os fantasmas. */
        public Map<String, String> scan(String prefix) {
            Map<String, String> out = new TreeMap<>();
            Snapshot s = level == Level.READ_UNCOMMITTED ? null : statementSnapshot();
            for (String k : db.keys(prefix)) {
                reads.add(k);
                Version v = s == null ? db.latest(k) : db.visibleVersion(k, s, xid);
                if (v != null) out.put(k, v.value);
            }
            reads.add(prefix + "*");                       // leitura do "predicado", para o SSI ver inserções
            return out;
        }

        public Result write(String key, String value) {
            return update(key, old -> value, false);
        }

        /**
         * UPDATE com a expressão avaliada sobre a versão mais nova já com commit (como {@code SET v = v + 1}).
         * No READ COMMITTED do Postgres, depois de esperar o lock, o UPDATE reavalia a linha atual: não perde escrita.
         */
        public Result increment(String key, int delta) {
            return update(key, old -> String.valueOf(Integer.parseInt(old) + delta), true);
        }

        /** SELECT ... FOR UPDATE: trava a linha (outros escritores e FOR UPDATE esperam) e lê. */
        public Result lockForUpdate(String key) {
            Result r = acquire(key);
            if (!r.ok_()) return r;
            reads.add(key);
            return Result.ok();
        }

        private Result acquire(String key) {
            if (level == Level.REPEATABLE_READ || level == Level.SERIALIZABLE) statementSnapshot();   // o snapshot vem antes de esperar o lock
            Long holder = db.rowLocks.get(key);
            if (holder != null && holder != xid) return new Result(Result.Kind.BLOCKED, holder, "espera o lock da T" + holder);
            Version latest = db.latest(key);
            if (latest != null && (level == Level.REPEATABLE_READ || level == Level.SERIALIZABLE)) {
                Snapshot s = statementSnapshot();
                boolean changedAfterSnapshot = latest.xmin != xid && !db.visible(latest.xmin, s, xid);
                if (changedAfterSnapshot) {
                    abort();
                    return new Result(Result.Kind.SERIALIZATION_FAILURE, latest.xmin,
                            "could not serialize access due to concurrent update (a T" + latest.xmin + " mudou a linha depois do snapshot)");
                }
            }
            db.rowLocks.put(key, xid);
            locks.add(key);
            return Result.ok();
        }

        private Result update(String key, UnaryOperator<String> fn, boolean reevaluateLatest) {
            Result r = acquire(key);
            if (!r.ok_()) return r;
            Version base = db.latest(key);
            String old;
            if (reevaluateLatest || level == Level.READ_UNCOMMITTED) old = base == null ? null : base.value;
            else {
                Version seen = db.visibleVersion(key, statementSnapshot(), xid);
                old = seen == null ? null : seen.value;
            }
            if (base != null && base.xmin == xid) {               // segunda escrita na mesma linha: troca a própria versão
                db.rows.get(key).remove(base);
                base = db.latest(key);
            }
            if (base != null) base.xmax = xid;
            db.rows.computeIfAbsent(key, k -> new ArrayList<>()).add(new Version(key, fn.apply(old), xid));
            writes.add(key);
            if (base == null) writes.add(prefixOf(key) + "*");   // inserção: conflita com quem leu o predicado
            return Result.ok();
        }

        private static String prefixOf(String key) {
            int i = key.indexOf(':');
            return i < 0 ? key : key.substring(0, i + 1);
        }

        /** Commit. No SERIALIZABLE, aborta se houver um ciclo rw com uma transação concorrente já commitada. */
        public Result commit() {
            if (db.status.get(xid) != Status.ACTIVE) return new Result(Result.Kind.SERIALIZATION_FAILURE, 0, "transação já abortada");
            if (level == Level.SERIALIZABLE) {
                for (Tx u : db.committedSerializable) {
                    boolean concurrent = u.committedAt > startedAt;
                    boolean iReadYourWrite = intersects(reads, u.writes);
                    boolean youReadMyWrite = intersects(u.reads, writes);
                    if (concurrent && iReadYourWrite && youReadMyWrite) {
                        abort();
                        return new Result(Result.Kind.SERIALIZATION_FAILURE, u.xid,
                                "could not serialize access due to read/write dependencies among transactions (ciclo com a T" + u.xid + ")");
                    }
                }
            }
            db.status.put(xid, Status.COMMITTED);
            committedAt = ++db.clock;
            if (level == Level.SERIALIZABLE) db.committedSerializable.add(this);
            release();
            return Result.ok();
        }

        public void abort() {
            if (db.status.get(xid) != Status.ACTIVE) return;
            db.status.put(xid, Status.ABORTED);
            release();
        }

        private void release() {
            for (String k : locks) db.rowLocks.remove(k);
            locks.clear();
            db.active.remove(xid);
        }

        public boolean isActive() {
            return db.status.get(xid) == Status.ACTIVE;
        }

        private static boolean intersects(Set<String> a, Set<String> b) {
            for (String x : a) if (b.contains(x)) return true;
            return false;
        }
    }
}
