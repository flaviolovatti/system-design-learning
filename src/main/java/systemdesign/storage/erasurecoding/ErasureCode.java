package systemdesign.storage.erasurecoding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Um código de apagamento linear: k fragmentos de dados viram n fragmentos guardados, cada um uma
 * combinação linear (sobre GF(256)) dos k originais. A linha r da matriz geradora diz como o
 * fragmento r é calculado a partir dos dados.
 *
 * Todos os esquemas desta demo são casos particulares:
 *  - replicação 3×: k = 1, três linhas [1] (cada cópia é o próprio dado);
 *  - paridade XOR (RAID-5): k linhas identidade + uma linha de 1s (soma = XOR de todos);
 *  - Reed-Solomon RS(k, m): identidade + m linhas de uma matriz de Cauchy, em que QUALQUER
 *    submatriz quadrada é invertível. Por isso quaisquer k dos n fragmentos bastam;
 *  - LRC (Azure): identidade + uma paridade XOR por grupo local + paridades globais de Cauchy.
 *
 * Reconstruir = achar k fragmentos disponíveis cujas linhas sejam linearmente independentes,
 * inverter essa submatriz k×k e multiplicar: isso devolve os dados; os fragmentos de paridade
 * perdidos são recalculados a partir deles.
 */
public final class ErasureCode {

    /** Resultado de uma reconstrução: os n fragmentos completos e quais foram lidos para isso. */
    public record Rebuild(byte[][] shards, int[] rowsRead) {
    }

    final String name;
    final int k;
    final int[][] rows;          // n × k
    /** Para LRC: grupo local de cada linha de dados/paridade local (−1 para paridade global). */
    final int[] localGroup;

    private ErasureCode(String name, int k, int[][] rows, int[] localGroup) {
        this.name = name;
        this.k = k;
        this.rows = rows;
        this.localGroup = localGroup;
    }

    // ---------- esquemas ----------

    public static ErasureCode replication(int copies) {
        int[][] rows = new int[copies][];
        for (int i = 0; i < copies; i++) rows[i] = new int[]{1};
        return new ErasureCode("replicação " + copies + "×", 1, rows, null);
    }

    public static ErasureCode xorParity(int k) {
        int[][] rows = new int[k + 1][];
        for (int i = 0; i < k; i++) rows[i] = unit(k, i);
        rows[k] = new int[k];
        Arrays.fill(rows[k], 1);
        return new ErasureCode("XOR " + k + "+1", k, rows, null);
    }

    public static ErasureCode reedSolomon(int k, int m) {
        if (k + m > 256) throw new IllegalArgumentException("k + m precisa caber em GF(256)");
        int[][] rows = new int[k + m][];
        for (int i = 0; i < k; i++) rows[i] = unit(k, i);
        for (int i = 0; i < m; i++) rows[k + i] = cauchyRow(k, i);
        return new ErasureCode("RS(" + k + "," + m + ")", k, rows, null);
    }

    /**
     * LRC(k, l, g) como no Azure Storage: k dados em l grupos locais, cada grupo com uma paridade XOR,
     * e g paridades globais de Cauchy sobre todos os k dados. Total n = k + l + g.
     */
    public static ErasureCode lrc(int k, int l, int g) {
        int groupSize = k / l;
        int n = k + l + g;
        int[][] rows = new int[n][];
        int[] group = new int[n];
        for (int i = 0; i < k; i++) {
            rows[i] = unit(k, i);
            group[i] = i / groupSize;
        }
        for (int j = 0; j < l; j++) {
            int[] r = new int[k];
            for (int i = j * groupSize; i < (j + 1) * groupSize; i++) r[i] = 1;
            rows[k + j] = r;
            group[k + j] = j;
        }
        for (int j = 0; j < g; j++) {
            rows[k + l + j] = cauchyRow(k, j);
            group[k + l + j] = -1;
        }
        return new ErasureCode("LRC(" + k + "," + l + "," + g + ")", k, rows, group);
    }

    private static int[] unit(int k, int i) {
        int[] r = new int[k];
        r[i] = 1;
        return r;
    }

    /** Linha i da matriz de Cauchy: C[i][j] = 1 / (x_i + y_j), com x_i = k + i e y_j = j (todos distintos). */
    private static int[] cauchyRow(int k, int i) {
        int[] r = new int[k];
        for (int j = 0; j < k; j++) r[j] = GF256.inv(GF256.add(k + i, j));
        return r;
    }

    // ---------- codificar ----------

    public int n() {
        return rows.length;
    }

    public int k() {
        return k;
    }

    public int parity() {
        return n() - k;
    }

    /** Espaço guardado por byte de dado: n/k. Replicação 3× = 3,0; RS(10,4) = 1,4. */
    public double storageFactor() {
        return (double) n() / k;
    }

    /** Divide {@code data} em k fragmentos iguais (com zeros no fim) e calcula os n fragmentos. */
    public byte[][] encode(byte[] data) {
        int size = (data.length + k - 1) / k;
        byte[][] dataShards = new byte[k][size];
        for (int j = 0; j < k; j++) {
            int from = j * size;
            int len = Math.max(0, Math.min(size, data.length - from));
            if (len > 0) System.arraycopy(data, from, dataShards[j], 0, len);
        }
        byte[][] out = new byte[n()][];
        for (int r = 0; r < n(); r++) out[r] = combine(rows[r], dataShards, size);
        return out;
    }

    /** Σ coef[j] · shards[j], byte a byte, em GF(256). */
    private static byte[] combine(int[] coef, byte[][] shards, int size) {
        byte[] out = new byte[size];
        for (int j = 0; j < coef.length; j++) {
            int c = coef[j];
            if (c == 0) continue;
            byte[] src = shards[j];
            if (c == 1) {
                for (int b = 0; b < size; b++) out[b] ^= src[b];
            } else {
                byte[] mulRow = GF256.MUL[c];
                for (int b = 0; b < size; b++) out[b] ^= mulRow[src[b] & 0xff];
            }
        }
        return out;
    }

    // ---------- reconstruir ----------

    /** Dá para recuperar tudo com os fragmentos marcados como disponíveis? (posto da submatriz = k) */
    public boolean recoverable(boolean[] available) {
        return pickIndependentRows(available) != null;
    }

    /**
     * Reconstrói os fragmentos que estão {@code null}. Lê os primeiros k fragmentos disponíveis que
     * sejam linearmente independentes (para RS, quaisquer k servem).
     */
    public Rebuild reconstruct(byte[][] shards) {
        boolean[] avail = new boolean[n()];
        int size = -1;
        for (int i = 0; i < n(); i++) {
            avail[i] = shards[i] != null;
            if (avail[i]) size = shards[i].length;
        }
        int[] use = pickIndependentRows(avail);
        if (use == null) throw new IllegalStateException(name + ": fragmentos insuficientes para reconstruir");
        int[][] sub = new int[k][];
        byte[][] src = new byte[k][];
        for (int i = 0; i < k; i++) {
            sub[i] = rows[use[i]];
            src[i] = shards[use[i]];
        }
        int[][] inv = invert(sub);
        byte[][] data = new byte[k][];
        for (int j = 0; j < k; j++) data[j] = combine(inv[j], src, size);
        byte[][] out = new byte[n()][];
        for (int r = 0; r < n(); r++) out[r] = shards[r] != null ? shards[r] : combine(rows[r], data, size);
        return new Rebuild(out, use);
    }

    /**
     * LRC: reconstrói UM fragmento de dados (ou paridade local) lendo só o seu grupo local
     * (XOR dos outros do grupo). Devolve os índices lidos; o fragmento é escrito em {@code shards}.
     */
    public int[] repairLocal(byte[][] shards, int lost) {
        if (localGroup == null || localGroup[lost] < 0) throw new IllegalArgumentException("sem grupo local");
        int g = localGroup[lost];
        List<Integer> read = new ArrayList<>();
        byte[] out = null;
        for (int i = 0; i < n(); i++) {
            if (i == lost || localGroup[i] != g) continue;
            if (shards[i] == null) throw new IllegalStateException("outro fragmento do grupo também está perdido");
            read.add(i);
            if (out == null) out = shards[i].clone();
            else for (int b = 0; b < out.length; b++) out[b] ^= shards[i][b];
        }
        shards[lost] = out;
        return read.stream().mapToInt(Integer::intValue).toArray();
    }

    public byte[] join(byte[][] shards, int length) {
        byte[] out = new byte[length];
        int size = shards[0].length;
        for (int j = 0; j < k && j * size < length; j++) {
            System.arraycopy(shards[j], 0, out, j * size, Math.min(size, length - j * size));
        }
        return out;
    }

    /** Escolhe k linhas disponíveis linearmente independentes (eliminação de Gauss incremental). */
    private int[] pickIndependentRows(boolean[] available) {
        List<int[]> basis = new ArrayList<>();      // linhas já reduzidas
        List<Integer> pivots = new ArrayList<>();
        int[] chosen = new int[k];
        int count = 0;
        for (int r = 0; r < n() && count < k; r++) {
            if (!available[r]) continue;
            int[] v = rows[r].clone();
            for (int b = 0; b < basis.size(); b++) {
                int p = pivots.get(b);
                if (v[p] != 0) {
                    int f = v[p];
                    int[] row = basis.get(b);
                    for (int j = 0; j < k; j++) v[j] ^= GF256.mul(f, row[j]);
                }
            }
            int pivot = -1;
            for (int j = 0; j < k; j++) if (v[j] != 0) { pivot = j; break; }
            if (pivot < 0) continue;                // dependente: não ajuda
            int inv = GF256.inv(v[pivot]);
            for (int j = 0; j < k; j++) v[j] = GF256.mul(v[j], inv);
            for (int b = 0; b < basis.size(); b++) {  // mantém a base reduzida
                int[] row = basis.get(b);
                if (row[pivot] != 0) {
                    int f = row[pivot];
                    for (int j = 0; j < k; j++) row[j] ^= GF256.mul(f, v[j]);
                }
            }
            basis.add(v);
            pivots.add(pivot);
            chosen[count++] = r;
        }
        return count == k ? chosen : null;
    }

    /** Inversa de uma matriz k×k sobre GF(256) (Gauss-Jordan). */
    static int[][] invert(int[][] m) {
        int k = m.length;
        int[][] a = new int[k][2 * k];
        for (int i = 0; i < k; i++) {
            System.arraycopy(m[i], 0, a[i], 0, k);
            a[i][k + i] = 1;
        }
        for (int col = 0; col < k; col++) {
            int p = col;
            while (p < k && a[p][col] == 0) p++;
            if (p == k) throw new IllegalStateException("matriz singular");
            int[] tmp = a[p]; a[p] = a[col]; a[col] = tmp;
            int inv = GF256.inv(a[col][col]);
            for (int j = 0; j < 2 * k; j++) a[col][j] = GF256.mul(a[col][j], inv);
            for (int i = 0; i < k; i++) {
                if (i == col || a[i][col] == 0) continue;
                int f = a[i][col];
                for (int j = 0; j < 2 * k; j++) a[i][j] ^= GF256.mul(f, a[col][j]);
            }
        }
        int[][] out = new int[k][k];
        for (int i = 0; i < k; i++) System.arraycopy(a[i], k, out[i], 0, k);
        return out;
    }

    public String name() {
        return name;
    }

    @Override
    public String toString() {
        return name;
    }
}
