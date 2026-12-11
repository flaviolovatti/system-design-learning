package systemdesign.casestudies.filesync;

import java.util.ArrayList;
import java.util.List;

/**
 * Como cortar um arquivo em pedaços (chunks).
 *
 *  - Tamanho fixo: corta a cada N bytes. Simples, mas um byte inserido no começo desloca todas as
 *    fronteiras: todos os chunks depois da edição mudam de conteúdo e de hash.
 *  - Definido pelo conteúdo (CDC): um hash rolante (Gear) olha os últimos ~32 bytes; corta onde o hash
 *    cai num padrão raro. A fronteira depende só dos bytes ao redor, então depois de uma edição as
 *    fronteiras se realinham e só os chunks perto dela mudam. É a ideia do rsync/LBFS, e o FastCDC é a
 *    versão rápida. Aqui: mínimo, média (pela máscara) e máximo de tamanho, como no FastCDC simplificado.
 */
final class Chunker {

    /** Tabela do Gear: 256 valores de 32 bits de um xorshift32 fixo (a página usa a mesma tabela). */
    static final int[] GEAR = new int[256];

    static {
        int x = 0x9E3779B9;
        for (int i = 0; i < 256; i++) {
            x ^= x << 13;
            x ^= x >>> 17;
            x ^= x << 5;
            GEAR[i] = x;
        }
    }

    private Chunker() {
    }

    /** Fronteiras [início, fim) com tamanho fixo. */
    static List<int[]> fixed(byte[] data, int size) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < data.length; i += size) out.add(new int[]{i, Math.min(data.length, i + size)});
        return out;
    }

    /**
     * Content-defined chunking com Gear. {@code avgBits} define a média esperada (2^avgBits bytes depois
     * do mínimo); o corte usa os bits ALTOS do hash, que dependem dos últimos 32 bytes.
     */
    static List<int[]> cdc(byte[] data, int min, int avgBits, int max) {
        List<int[]> out = new ArrayList<>();
        int start = 0;
        while (start < data.length) {
            int end = Math.min(data.length, start + max);
            int cut = end;
            int h = 0;
            for (int i = start; i < end; i++) {
                h = (h << 1) + GEAR[data[i] & 0xff];
                if (i - start + 1 >= min && (h >>> (32 - avgBits)) == 0) {
                    cut = i + 1;
                    break;
                }
            }
            out.add(new int[]{start, cut});
            start = cut;
        }
        return out;
    }
}
