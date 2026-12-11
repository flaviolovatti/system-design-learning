package systemdesign.caching.lru;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * As três políticas de escrita clássicas, sobre um banco simulado que conta operações e custo.
 *
 *  CACHE-ASIDE (lazy loading) — a aplicação cuida de tudo:
 *     ler:     cache → miss → banco → guarda no cache
 *     escrever: banco → APAGA do cache (a próxima leitura recarrega)
 *     O mais comum (Redis/Memcached + app). Só cacheia o que é lido.
 *
 *  WRITE-THROUGH — toda escrita vai ao banco E ao cache, de forma síncrona:
 *     o cache está sempre atualizado; a escrita fica mais lenta; cacheia até o que ninguém lê.
 *
 *  WRITE-BEHIND (write-back) — a escrita vai só ao cache; o banco é atualizado depois, em lote:
 *     escrita rapidíssima e várias escritas na mesma chave viram uma só (coalescência);
 *     mas se o processo cair antes do flush, essas escritas SE PERDEM, e quem lê o banco direto vê dado velho.
 */
final class WritePolicies {

    /** Banco simulado: guarda os dados e soma um custo fixo por operação. */
    static final class Database {
        static final double READ_MS = 20, WRITE_MS = 30;
        final Map<String, String> data = new HashMap<>();
        long reads, writes;

        String read(String k) { reads++; return data.get(k); }

        void write(String k, String v) { writes++; data.put(k, v); }
    }

    interface Store {
        String read(String key);

        /** @return custo simulado da escrita, em ms, para quem chamou */
        double write(String key, String value);

        String name();
    }

    static final double CACHE_MS = 0.5;

    static Store cacheAside(Database db, int capacity) {
        LruCache<String, String> cache = new LruCache<>(capacity);
        return new Store() {
            public String read(String k) {
                String v = cache.get(k);
                if (v != null) return v;
                v = db.read(k);
                if (v != null) cache.put(k, v);
                return v;
            }

            public double write(String k, String v) {
                db.write(k, v);
                cache.remove(k);                       // invalida; não atualiza (ver Cenário 5)
                return Database.WRITE_MS + CACHE_MS;
            }

            public String name() { return "cache-aside"; }
        };
    }

    static Store writeThrough(Database db, int capacity) {
        LruCache<String, String> cache = new LruCache<>(capacity);
        return new Store() {
            public String read(String k) {
                String v = cache.get(k);
                if (v != null) return v;
                v = db.read(k);
                if (v != null) cache.put(k, v);
                return v;
            }

            public double write(String k, String v) {
                db.write(k, v);                        // síncrono: só confirma depois do banco
                cache.put(k, v);
                return Database.WRITE_MS + CACHE_MS;
            }

            public String name() { return "write-through"; }
        };
    }

    /** Write-behind com flush manual (em produção: a cada N ms ou N escritas). */
    static final class WriteBehind implements Store {
        private final Database db;
        private final LruCache<String, String> cache;
        private final Map<String, String> dirty = new LinkedHashMap<>();   // chave → último valor (coalesce)
        long writesAccepted;

        WriteBehind(Database db, int capacity) {
            this.db = db;
            // um item "sujo" despejado do cache precisa ir ao banco antes de sumir
            this.cache = new LruCache<>(capacity, 0, System::currentTimeMillis, (k, v) -> flushKey(k));
        }

        public String read(String k) {
            String v = cache.get(k);
            if (v != null) return v;
            v = dirty.containsKey(k) ? dirty.get(k) : db.read(k);
            if (v != null) cache.put(k, v);
            return v;
        }

        public double write(String k, String v) {
            writesAccepted++;
            cache.put(k, v);
            dirty.put(k, v);                            // 100 escritas na mesma chave = 1 escrita no banco
            return CACHE_MS;
        }

        void flush() {
            dirty.forEach(db::write);
            dirty.clear();
        }

        private void flushKey(String k) {
            String v = dirty.remove(k);
            if (v != null) db.write(k, v);
        }

        /** O processo cai: o que não foi para o banco se perde. */
        int crash() {
            int lost = dirty.size();
            dirty.clear();
            return lost;
        }

        int pending() { return dirty.size(); }

        public String name() { return "write-behind"; }
    }
}
