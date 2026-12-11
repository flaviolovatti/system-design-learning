package systemdesign.dataprocessing.cdc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Um banco com uma tabela de produtos e um log de transações (WAL), o que o CDC lê.
 *
 * Toda transação COMMITADA vira entradas no log, na ordem de commit, cada uma com:
 *  - LSN (log sequence number): posição no log, sempre crescente;
 *  - operação (INSERT, UPDATE, DELETE) e a linha ANTES e DEPOIS da mudança;
 *  - instante do commit.
 * Transações desfeitas (rollback) não deixam nada no log lógico.
 *
 * A coluna {@code updated_at} recebe o instante do COMEÇO da transação, como o {@code now()} do
 * Postgres. É o detalhe que faz o polling por {@code updated_at} perder transações longas.
 */
public final class Database {

    public record Row(int id, String name, int price, long updatedAt) {
    }

    public enum Op { INSERT, UPDATE, DELETE }

    /** Uma entrada do log: o que o CDC publica como evento de mudança. */
    public record Change(long lsn, long txId, Op op, Row before, Row after, long commitTime) {
        public int key() {
            return after != null ? after.id() : before.id();
        }
    }

    /** Uma operação pedida por uma transação (preço novo, inserção ou remoção). */
    public record Write(Op op, int id, int price) {
    }

    final Map<Integer, Row> rows = new TreeMap<>();
    final List<Change> wal = new ArrayList<>();
    private long nextLsn = 1;
    private long nextTx = 1;
    long walBytes;

    /** Aplica uma transação inteira no instante do commit. Devolve as entradas que ela gerou no log. */
    public List<Change> commit(List<Write> writes, long startTime, long commitTime) {
        long tx = nextTx++;
        List<Change> out = new ArrayList<>();
        for (Write w : writes) {
            Row before = rows.get(w.id());
            Change c;
            switch (w.op()) {
                case INSERT, UPDATE -> {
                    Row after = new Row(w.id(), "produto-" + w.id(), w.price(), startTime);
                    rows.put(w.id(), after);
                    c = new Change(nextLsn++, tx, before == null ? Op.INSERT : Op.UPDATE, before, after, commitTime);
                }
                case DELETE -> {
                    if (before == null) continue;
                    rows.remove(w.id());
                    c = new Change(nextLsn++, tx, Op.DELETE, before, null, commitTime);
                }
                default -> throw new IllegalStateException();
            }
            wal.add(c);
            walBytes += 120 + (c.before() == null ? 0 : 40) + (c.after() == null ? 0 : 40);
            out.add(c);
        }
        return out;
    }

    public long currentLsn() {
        return nextLsn - 1;
    }

    /** Entradas do log depois de {@code lsn} (o que um leitor de CDC pede). */
    public List<Change> readAfter(long lsn, int max) {
        List<Change> out = new ArrayList<>();
        int i = lowerBound(lsn + 1);
        for (; i < wal.size() && out.size() < max; i++) out.add(wal.get(i));
        return out;
    }

    private int lowerBound(long lsn) {
        int lo = 0, hi = wal.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (wal.get(mid).lsn() < lsn) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    public Map<Integer, Row> rows() {
        return rows;
    }

    public List<Change> wal() {
        return wal;
    }
}
