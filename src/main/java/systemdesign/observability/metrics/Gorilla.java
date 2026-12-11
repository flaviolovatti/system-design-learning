package systemdesign.observability.metrics;

import java.util.ArrayList;
import java.util.List;

/**
 * Compressão Gorilla (Pelkonen et al., Facebook, VLDB 2015), a mesma ideia do chunk XOR do Prometheus.
 *
 * Uma amostra crua é (timestamp de 64 bits, valor double de 64 bits) = 16 bytes. Duas observações
 * tornam quase tudo redundante:
 *
 *  TIMESTAMPS: o scrape acontece a cada 15 s. O delta entre amostras é quase sempre 15 000 ms, e o
 *  "delta do delta" (dod) é quase sempre 0. Codificação do dod:
 *    0                 → '0'                    (1 bit)
 *    [-64, 63]         → '10'   + 7 bits        (9 bits)
 *    [-256, 255]       → '110'  + 9 bits        (12 bits)
 *    [-2048, 2047]     → '1110' + 12 bits       (16 bits)
 *    outro             → '1111' + 32 bits       (36 bits)
 *
 *  VALORES: valores vizinhos são parecidos. O XOR de dois doubles próximos tem zeros à esquerda (sinal
 *  e expoente iguais) e muitas vezes à direita. Codificação do XOR com o valor anterior:
 *    XOR == 0                                   → '0'                       (valor repetido: 1 bit)
 *    bits significativos cabem na janela anterior → '10' + só esses bits
 *    senão                                      → '11' + 5 bits (zeros à esquerda) + 6 bits (tamanho) + bits
 */
public final class Gorilla {

    /** Escritor de bits. */
    static final class BitWriter {
        private final List<Long> words = new ArrayList<>();
        private long cur;
        private int used;     // bits usados em cur
        long bits;

        void write(long value, int n) {
            for (int i = n - 1; i >= 0; i--) {
                cur = (cur << 1) | ((value >>> i) & 1);
                used++;
                bits++;
                if (used == 64) {
                    words.add(cur);
                    cur = 0;
                    used = 0;
                }
            }
        }

        long[] toArray() {
            long[] out = new long[words.size() + (used > 0 ? 1 : 0)];
            for (int i = 0; i < words.size(); i++) out[i] = words.get(i);
            if (used > 0) out[out.length - 1] = cur << (64 - used);
            return out;
        }
    }

    /** Leitor de bits. */
    static final class BitReader {
        private final long[] words;
        private long pos;

        BitReader(long[] words) {
            this.words = words;
        }

        long read(int n) {
            long v = 0;
            for (int i = 0; i < n; i++) {
                int w = (int) (pos >>> 6), b = 63 - (int) (pos & 63);
                v = (v << 1) | ((words[w] >>> b) & 1);
                pos++;
            }
            return v;
        }

        boolean bit() {
            return read(1) == 1;
        }
    }

    /** Um chunk comprimido de uma série. */
    public static final class Chunk {
        private final BitWriter w = new BitWriter();
        private int count;
        private long prevTs, prevDelta;
        private long prevBits;
        private int prevLeading = -1, prevTrailing;
        // estatísticas de quantas amostras caíram em cada caso
        final long[] tsCases = new long[5];
        final long[] valCases = new long[3];

        public void append(long ts, double value) {
            long bits = Double.doubleToRawLongBits(value);
            if (count == 0) {
                w.write(ts, 64);
                w.write(bits, 64);
            } else if (count == 1) {
                long delta = ts - prevTs;
                w.write(delta, 14);                       // primeiro delta em 14 bits (cabe até ~16 s)
                prevDelta = delta;
                writeValue(bits);
            } else {
                long delta = ts - prevTs, dod = delta - prevDelta;
                if (dod == 0) { w.write(0, 1); tsCases[0]++; }
                else if (dod >= -64 && dod <= 63) { w.write(0b10, 2); w.write(dod, 7); tsCases[1]++; }
                else if (dod >= -256 && dod <= 255) { w.write(0b110, 3); w.write(dod, 9); tsCases[2]++; }
                else if (dod >= -2048 && dod <= 2047) { w.write(0b1110, 4); w.write(dod, 12); tsCases[3]++; }
                else { w.write(0b1111, 4); w.write(dod, 32); tsCases[4]++; }
                prevDelta = delta;
                writeValue(bits);
            }
            prevTs = ts;
            prevBits = bits;
            count++;
        }

        private void writeValue(long bits) {
            long xor = bits ^ prevBits;
            if (xor == 0) {
                w.write(0, 1);
                valCases[0]++;
                return;
            }
            int leading = Math.min(31, Long.numberOfLeadingZeros(xor)), trailing = Long.numberOfTrailingZeros(xor);
            if (prevLeading >= 0 && leading >= prevLeading && trailing >= prevTrailing) {
                w.write(0b10, 2);                          // reaproveita a janela anterior
                int len = 64 - prevLeading - prevTrailing;
                w.write(xor >>> prevTrailing, len);
                valCases[1]++;
            } else {
                int len = 64 - leading - trailing;
                w.write(0b11, 2);
                w.write(leading, 5);
                w.write(len - 1, 6);                       // len ∈ [1, 64] guardado como len − 1
                w.write(xor >>> trailing, len);
                prevLeading = leading;
                prevTrailing = trailing;
                valCases[2]++;
            }
        }

        public int count() {
            return count;
        }

        public long bits() {
            return w.bits;
        }

        public double bytesPerSample() {
            return count == 0 ? 0 : w.bits / 8.0 / count;
        }

        /** Decodifica tudo de volta (para verificar que a compressão é sem perdas). */
        public List<double[]> decode() {
            List<double[]> out = new ArrayList<>(count);
            BitReader r = new BitReader(w.toArray());
            long ts = 0, delta = 0, bits = 0;
            int leading = 0, trailing = 0;
            for (int i = 0; i < count; i++) {
                if (i == 0) {
                    ts = r.read(64);
                    bits = r.read(64);
                } else {
                    if (i == 1) {
                        delta = r.read(14);
                    } else {
                        long dod;
                        if (!r.bit()) dod = 0;
                        else if (!r.bit()) dod = signExtend(r.read(7), 7);
                        else if (!r.bit()) dod = signExtend(r.read(9), 9);
                        else if (!r.bit()) dod = signExtend(r.read(12), 12);
                        else dod = signExtend(r.read(32), 32);
                        delta += dod;
                    }
                    ts += delta;
                    if (r.bit()) {
                        if (r.bit()) {
                            leading = (int) r.read(5);
                            int len = (int) r.read(6) + 1;
                            trailing = 64 - leading - len;
                        }
                        int len = 64 - leading - trailing;
                        bits ^= r.read(len) << trailing;
                    }
                }
                out.add(new double[]{ts, Double.longBitsToDouble(bits)});
            }
            return out;
        }

        private static long signExtend(long v, int n) {
            return (v << (64 - n)) >> (64 - n);
        }
    }

    private Gorilla() {
    }
}
