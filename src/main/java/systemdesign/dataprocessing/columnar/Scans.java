package systemdesign.dataprocessing.columnar;

import java.nio.charset.StandardCharsets;

/**
 * A mesma consulta analítica executada de quatro jeitos:
 *
 *   SELECT regiao, SUM(total) FROM vendas WHERE data BETWEEN :de AND :ate GROUP BY regiao
 *
 *  - por linha: os registros ficam inteiros e contíguos (como numa página de um banco OLTP). Para ler
 *    3 colunas, o disco entrega as 16, porque elas estão lado a lado;
 *  - por coluna: só os 3 arrays necessários são lidos;
 *  - tupla a tupla (modelo Volcano): um interpretador avalia uma árvore de expressões por linha,
 *    com uma chamada virtual por nó;
 *  - vetorizado: processa lotes de 1.024 valores em laços apertados, com um vetor de seleção.
 */
final class Scans {

    record Result(long[] sumByRegion, long rowsMatched) {
    }

    private Scans() {
    }

    // ---------- armazenamento por linha ----------

    /** Tabela em formato de linha: {@code rows × rowWidth} bytes, colunas em offsets fixos, texto preenchido com zeros. */
    static final class RowStore {
        final byte[] data;
        final int width;
        final int[] offset = new int[SalesTable.COLUMNS.length];
        final int rows;

        RowStore(SalesTable t) {
            int o = 0;
            for (int c = 0; c < SalesTable.COLUMNS.length; c++) {
                offset[c] = o;
                o += SalesTable.COLUMNS[c].width();
            }
            width = o;
            rows = t.rows;
            data = new byte[rows * width];
            for (int r = 0; r < rows; r++) {
                int base = r * width;
                for (int c = 0; c < SalesTable.COLUMNS.length; c++) {
                    SalesTable.Column col = SalesTable.COLUMNS[c];
                    if (col.isText()) {
                        byte[] s = col.dictionary()[(int) t.cols[c][r]].getBytes(StandardCharsets.UTF_8);
                        System.arraycopy(s, 0, data, base + offset[c], Math.min(s.length, col.width()));
                    } else {
                        long v = t.cols[c][r];
                        for (int b = 0; b < col.width(); b++) data[base + offset[c] + b] = (byte) (v >>> (8 * b));
                    }
                }
            }
        }

        long readLong(int row, int col, int bytes) {
            int p = row * width + offset[col];
            long v = 0;
            for (int b = 0; b < bytes; b++) v |= (long) (data[p + b] & 0xFF) << (8 * b);
            return v;
        }
    }

    static Result rowScan(RowStore rs, long from, long to) {
        long[] sum = new long[SalesTable.REGIONS.length];
        long matched = 0;
        // o texto da região vira uma chave pelos 8 primeiros bytes (os nomes diferem já no início)
        long[] keys = new long[SalesTable.REGIONS.length];
        for (int i = 0; i < keys.length; i++) {
            byte[] s = SalesTable.REGIONS[i].getBytes(StandardCharsets.UTF_8);
            for (int b = 0; b < Math.min(8, s.length); b++) keys[i] |= (long) (s[b] & 0xFF) << (8 * b);
        }
        for (int r = 0; r < rs.rows; r++) {
            long date = rs.readLong(r, SalesTable.DATE, 4);
            if (date < from || date > to) continue;
            long key = rs.readLong(r, SalesTable.REGION, 8);
            int region = 0;
            while (keys[region] != key) region++;
            sum[region] += rs.readLong(r, SalesTable.TOTAL, 8);
            matched++;
        }
        return new Result(sum, matched);
    }

    // ---------- por coluna ----------

    static Result columnScan(SalesTable t, long from, long to) {
        long[] date = t.cols[SalesTable.DATE], region = t.cols[SalesTable.REGION], total = t.cols[SalesTable.TOTAL];
        long[] sum = new long[SalesTable.REGIONS.length];
        long matched = 0;
        for (int r = 0; r < t.rows; r++) {
            long d = date[r];
            if (d >= from && d <= to) {
                sum[(int) region[r]] += total[r];
                matched++;
            }
        }
        return new Result(sum, matched);
    }

    // ---------- tupla a tupla (interpretador) ----------

    interface Expr {
        long eval(int row);
    }

    record ColRef(long[] col) implements Expr {
        public long eval(int row) {
            return col[row];
        }
    }

    record Const(long v) implements Expr {
        public long eval(int row) {
            return v;
        }
    }

    record Ge(Expr a, Expr b) implements Expr {
        public long eval(int row) {
            return a.eval(row) >= b.eval(row) ? 1 : 0;
        }
    }

    record Le(Expr a, Expr b) implements Expr {
        public long eval(int row) {
            return a.eval(row) <= b.eval(row) ? 1 : 0;
        }
    }

    record And(Expr a, Expr b) implements Expr {
        public long eval(int row) {
            return a.eval(row) != 0 && b.eval(row) != 0 ? 1 : 0;
        }
    }

    /** Uma linha por vez: cada linha atravessa a árvore de expressões inteira. */
    static Result tupleAtATime(SalesTable t, long from, long to) {
        Expr date = new ColRef(t.cols[SalesTable.DATE]);
        Expr filter = new And(new Ge(date, new Const(from)), new Le(date, new Const(to)));
        Expr group = new ColRef(t.cols[SalesTable.REGION]);
        Expr value = new ColRef(t.cols[SalesTable.TOTAL]);
        long[] sum = new long[SalesTable.REGIONS.length];
        long matched = 0;
        for (int r = 0; r < t.rows; r++) {
            if (filter.eval(r) != 0) {
                sum[(int) group.eval(r)] += value.eval(r);
                matched++;
            }
        }
        return new Result(sum, matched);
    }

    /** Lotes de 1.024: primeiro o filtro gera um vetor de seleção, depois a agregação percorre só os selecionados. */
    static Result vectorized(SalesTable t, long from, long to) {
        long[] date = t.cols[SalesTable.DATE], region = t.cols[SalesTable.REGION], total = t.cols[SalesTable.TOTAL];
        long[] sum = new long[SalesTable.REGIONS.length];
        int[] sel = new int[1024];
        long matched = 0;
        for (int start = 0; start < t.rows; start += 1024) {
            int end = Math.min(t.rows, start + 1024), k = 0;
            for (int r = start; r < end; r++) {
                sel[k] = r;
                long d = date[r];
                k += (d >= from & d <= to) ? 1 : 0;      // sem desvio: o processador não precisa adivinhar
            }
            for (int i = 0; i < k; i++) sum[(int) region[sel[i]]] += total[sel[i]];
            matched += k;
        }
        return new Result(sum, matched);
    }

    /** Onde os resultados medidos vão parar: sem isso, a JIT pode eliminar a consulta inteira como código morto. */
    static volatile long sink;

    /** Menor tempo (ms) de {@code reps} execuções, depois de 3 aquecimentos. O resultado é sempre consumido. */
    static double bestMs(int reps, java.util.function.Supplier<Result> query) {
        for (int i = 0; i < 3; i++) consume(query.get());
        double best = Double.MAX_VALUE;
        for (int i = 0; i < reps; i++) {
            long t0 = System.nanoTime();
            Result r = query.get();
            best = Math.min(best, (System.nanoTime() - t0) / 1e6);
            consume(r);
        }
        return best;
    }

    private static void consume(Result r) {
        long s = r.rowsMatched();
        for (long x : r.sumByRegion()) s += x;
        sink += s;
    }
}
