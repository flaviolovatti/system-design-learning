package systemdesign.dataprocessing.columnar;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Codificações leves de coluna, como as do Parquet, ORC e ClickHouse. Todas codificam para bytes de
 * verdade e decodificam de volta: a demo confere que o resultado é idêntico à coluna original.
 *
 *  - PLAIN: cada valor na largura da coluna (o que uma linha guardaria).
 *  - DICT: guarda cada valor distinto uma vez e troca os valores por códigos de poucos bits.
 *    Ótimo para baixa cardinalidade (região: 5 valores cabem em 3 bits).
 *  - RLE: pares (valor, quantas vezes repete). Ótimo quando a coluna está ordenada e repete muito.
 *  - DELTA: guarda a diferença para o valor anterior em varint. Ótimo para valores que crescem devagar
 *    (order_id, data em ordem de tempo).
 *  - FOR (frame of reference + bit-packing): por bloco de 8.192 valores, guarda o mínimo e cada valor
 *    como (valor − mínimo) com só os bits necessários. Ótimo para números num intervalo estreito.
 *
 * Por que funciona tão bem numa coluna e mal numa linha: uma coluna tem um tipo só e valores parecidos
 * lado a lado. Uma linha mistura texto, datas e dinheiro.
 */
public final class Encodings {

    public enum Kind { PLAIN, DICT, RLE, DELTA, FOR }

    static final int BLOCK = 8_192;

    private Encodings() {
    }

    /** Tamanho em bytes da coluna codificada com {@code kind}. */
    public static int size(Kind kind, long[] v, SalesTable.Column col) {
        return encode(kind, v, col).length;
    }

    public static byte[] encode(Kind kind, long[] v, SalesTable.Column col) {
        Out out = new Out();
        switch (kind) {
            case PLAIN -> {
                for (long x : v) out.fixed(x, col.width());
            }
            case DICT -> {
                long[] dict = distinct(v);
                out.varint(dict.length);
                if (col.isText()) {
                    for (long d : dict) out.text(col.dictionary()[(int) d]);
                } else {
                    for (long d : dict) out.fixed(d, col.width());
                }
                long[] codes = new long[v.length];
                for (int i = 0; i < v.length; i++) codes[i] = Arrays.binarySearch(dict, v[i]);
                writeFor(out, codes);
            }
            case RLE -> {
                if (col.isText()) dictionaryHeader(out, col);
                for (int i = 0; i < v.length; ) {
                    int j = i;
                    while (j < v.length && v[j] == v[i]) j++;
                    out.varint(zigzag(v[i]));
                    out.varint(j - i);
                    i = j;
                }
            }
            case DELTA -> {
                long prev = 0;
                for (long x : v) {
                    out.varint(zigzag(x - prev));
                    prev = x;
                }
            }
            case FOR -> {
                if (col.isText()) dictionaryHeader(out, col);
                writeFor(out, v);
            }
        }
        return out.toByteArray();
    }

    public static long[] decode(Kind kind, byte[] data, int n, SalesTable.Column col) {
        In in = new In(data);
        long[] v = new long[n];
        switch (kind) {
            case PLAIN -> {
                for (int i = 0; i < n; i++) v[i] = in.fixed(col.width());
            }
            case DICT -> {
                int k = (int) in.varint();
                long[] dict = new long[k];
                for (int i = 0; i < k; i++) dict[i] = col.isText() ? indexOf(col.dictionary(), in.text()) : in.fixed(col.width());
                long[] codes = readFor(in, n);
                for (int i = 0; i < n; i++) v[i] = dict[(int) codes[i]];
            }
            case RLE -> {
                if (col.isText()) skipDictionaryHeader(in, col);
                for (int i = 0; i < n; ) {
                    long value = unzigzag(in.varint());
                    int run = (int) in.varint();
                    for (int r = 0; r < run; r++) v[i++] = value;
                }
            }
            case DELTA -> {
                long prev = 0;
                for (int i = 0; i < n; i++) {
                    prev += unzigzag(in.varint());
                    v[i] = prev;
                }
            }
            case FOR -> {
                if (col.isText()) skipDictionaryHeader(in, col);
                return readFor(in, n);
            }
        }
        return v;
    }

    /** A melhor codificação para a coluna e o seu tamanho. */
    public static Kind best(long[] v, SalesTable.Column col) {
        Kind best = Kind.PLAIN;
        int bestSize = size(Kind.PLAIN, v, col);
        for (Kind k : Kind.values()) {
            if (k == Kind.PLAIN) continue;
            if (k == Kind.DICT && distinctCount(v) > 65_536) continue;   // dicionário enorme não compensa
            int s = size(k, v, col);
            if (s < bestSize) {
                best = k;
                bestSize = s;
            }
        }
        return best;
    }

    // ---------- FOR + bit-packing por bloco ----------

    private static void writeFor(Out out, long[] v) {
        for (int start = 0; start < v.length; start += BLOCK) {
            int end = Math.min(v.length, start + BLOCK);
            long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
            for (int i = start; i < end; i++) {
                min = Math.min(min, v[i]);
                max = Math.max(max, v[i]);
            }
            int bits = 64 - Long.numberOfLeadingZeros(max - min);
            out.fixed(min, 8);
            out.write(bits);
            BitWriter bw = new BitWriter();
            for (int i = start; i < end; i++) bw.write(v[i] - min, bits);
            out.writeBytes(bw.bytes());
        }
    }

    private static long[] readFor(In in, int n) {
        long[] v = new long[n];
        for (int start = 0; start < n; start += BLOCK) {
            int end = Math.min(n, start + BLOCK);
            long min = in.fixed(8);
            int bits = in.read();
            int bytes = (int) (((long) (end - start) * bits + 7) / 8);
            BitReader br = new BitReader(in.take(bytes));
            for (int i = start; i < end; i++) v[i] = min + br.read(bits);
        }
        return v;
    }

    /** Bits por valor usados pelo FOR no bloco que começa em {@code start} (para a demo mostrar). */
    static int forBits(long[] v, int start) {
        int end = Math.min(v.length, start + BLOCK);
        long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
        for (int i = start; i < end; i++) {
            min = Math.min(min, v[i]);
            max = Math.max(max, v[i]);
        }
        return 64 - Long.numberOfLeadingZeros(max - min);
    }

    // ---------- utilidades ----------

    private static void dictionaryHeader(Out out, SalesTable.Column col) {
        out.varint(col.dictionary().length);
        for (String s : col.dictionary()) out.text(s);
    }

    private static void skipDictionaryHeader(In in, SalesTable.Column col) {
        int k = (int) in.varint();
        for (int i = 0; i < k; i++) in.text();
    }

    static long[] distinct(long[] v) {
        long[] c = v.clone();
        Arrays.sort(c);
        int k = 0;
        for (int i = 0; i < c.length; i++) if (i == 0 || c[i] != c[i - 1]) c[k++] = c[i];
        return Arrays.copyOf(c, k);
    }

    static int distinctCount(long[] v) {
        return distinct(v).length;
    }

    private static int indexOf(String[] dict, String s) {
        for (int i = 0; i < dict.length; i++) if (dict[i].equals(s)) return i;
        throw new IllegalStateException(s);
    }

    private static long zigzag(long x) {
        return (x << 1) ^ (x >> 63);
    }

    private static long unzigzag(long x) {
        return (x >>> 1) ^ -(x & 1);
    }

    private static final class Out extends ByteArrayOutputStream {
        void fixed(long x, int width) {
            for (int b = 0; b < width; b++) write((int) (x >>> (8 * b)));
        }

        void varint(long x) {
            while ((x & ~0x7FL) != 0) {
                write((int) ((x & 0x7F) | 0x80));
                x >>>= 7;
            }
            write((int) x);
        }

        void text(String s) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            varint(b.length);
            writeBytes(b);
        }
    }

    private static final class In {
        private final byte[] d;
        private int p;

        In(byte[] d) {
            this.d = d;
        }

        int read() {
            return d[p++] & 0xFF;
        }

        long fixed(int width) {
            long x = 0;
            for (int b = 0; b < width; b++) x |= (long) read() << (8 * b);
            if (width < 8 && (x & (1L << (8 * width - 1))) != 0) x |= -1L << (8 * width);   // sinal
            return x;
        }

        long varint() {
            long x = 0;
            int shift = 0;
            int b;
            do {
                b = read();
                x |= (long) (b & 0x7F) << shift;
                shift += 7;
            } while ((b & 0x80) != 0);
            return x;
        }

        String text() {
            int len = (int) varint();
            String s = new String(d, p, len, StandardCharsets.UTF_8);
            p += len;
            return s;
        }

        byte[] take(int n) {
            byte[] b = Arrays.copyOfRange(d, p, p + n);
            p += n;
            return b;
        }
    }

    /** Escreve valores de {@code bits} bits, em sequência, num acumulador de 64 bits. */
    private static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private long acc;
        private int n;

        void write(long value, int bits) {
            if (bits == 0) return;
            acc |= value << n;
            int total = n + bits;
            if (total >= 64) {
                for (int b = 0; b < 8; b++) out.write((int) (acc >>> (8 * b)));
                acc = n == 0 ? 0 : value >>> (64 - n);
                total -= 64;
            }
            n = total;
        }

        byte[] bytes() {
            for (int b = 0; b < (n + 7) / 8; b++) out.write((int) (acc >>> (8 * b)));
            acc = 0;
            n = 0;
            return out.toByteArray();
        }
    }

    private static final class BitReader {
        private final byte[] d;
        private long pos;

        BitReader(byte[] d) {
            this.d = d;
        }

        long read(int bits) {
            long v = 0;
            int got = 0;
            while (got < bits) {
                int idx = (int) (pos >>> 3), off = (int) (pos & 7);
                int take = Math.min(8 - off, bits - got);
                long chunk = ((d[idx] & 0xFF) >>> off) & ((1 << take) - 1);
                v |= chunk << got;
                got += take;
                pos += take;
            }
            return v;
        }
    }
}
