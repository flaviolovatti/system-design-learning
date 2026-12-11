package systemdesign.storage.invertedindex;

import java.io.ByteArrayOutputStream;

/**
 * Compressão de postings: delta + varint.
 *
 * Os docIds estão ordenados, então guarda-se a DIFERENÇA para o anterior: [3, 9, 10, 57] vira [3, 6, 1, 47].
 * Diferenças são números pequenos, e o varint gasta 1 byte para valores até 127, 2 até 16.383, e assim por diante
 * (7 bits de dado por byte, o bit mais alto diz "tem mais um byte"). Termos comuns, com docIds próximos,
 * comprimem muito; termos raros, com saltos grandes, comprimem menos.
 * Lucene usa variações mais rápidas (blocos de 128 com bit-packing, PForDelta), mas a ideia é a mesma.
 */
public final class PostingsCodec {

    private PostingsCodec() {
    }

    public static byte[] encode(int[] sortedDocs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int prev = 0;
        for (int d : sortedDocs) {
            writeVarint(out, d - prev);
            prev = d;
        }
        return out.toByteArray();
    }

    public static int[] decode(byte[] data, int count) {
        int[] out = new int[count];
        int pos = 0, prev = 0;
        for (int i = 0; i < count; i++) {
            int v = 0, shift = 0;
            byte b;
            do {
                b = data[pos++];
                v |= (b & 0x7F) << shift;
                shift += 7;
            } while ((b & 0x80) != 0);
            prev += v;
            out[i] = prev;
        }
        return out;
    }

    static void writeVarint(ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    static int varintSize(int v) {
        int n = 1;
        while ((v & ~0x7F) != 0) { n++; v >>>= 7; }
        return n;
    }

    /** Bytes de uma sequência qualquer de inteiros pequenos (frequências, deltas de posição) em varint. */
    static long varintBytes(int[] values, int count, boolean delta) {
        long bytes = 0;
        int prev = 0;
        for (int i = 0; i < count; i++) {
            bytes += varintSize(delta ? values[i] - prev : values[i]);
            prev = values[i];
        }
        return bytes;
    }
}
