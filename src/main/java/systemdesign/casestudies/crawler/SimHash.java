package systemdesign.casestudies.crawler;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Impressões digitais de conteúdo.
 *
 *  - Hash exato: qualquer letra diferente muda tudo. Pega espelhos (o mesmo texto em outra URL).
 *  - SimHash (Charikar, 2002): cada palavra vota em cada um dos 64 bits; textos quase iguais ficam com
 *    quase os mesmos bits. Duas páginas a até 3 bits de distância são tratadas como a mesma (o Google
 *    descreveu esse limiar para páginas da web em 2007).
 *
 * Para achar vizinhos sem comparar com todas as páginas: se duas impressões diferem em no máximo 3 bits,
 * pelo menos um dos 4 blocos de 16 bits é idêntico (casa dos pombos). Indexa cada bloco e só compara
 * com quem bate num bloco.
 */
final class SimHash {

    private SimHash() {
    }

    static long hash64(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xff);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return h;
    }

    static long exact(List<String> tokens) {
        return hash64(String.join(" ", tokens));
    }

    static long simhash(List<String> tokens) {
        int[] votes = new int[64];
        for (String t : tokens) {
            long h = hash64(t);
            for (int b = 0; b < 64; b++) votes[b] += ((h >>> b) & 1) == 1 ? 1 : -1;
        }
        long out = 0;
        for (int b = 0; b < 64; b++) if (votes[b] > 0) out |= 1L << b;
        return out;
    }

    /** Índice de impressões para achar quase duplicatas (distância de Hamming ≤ {@code maxBits}, até 3). */
    static final class Index {
        private final List<Map<Integer, List<Long>>> blocks = new ArrayList<>();
        private final int maxBits;
        long comparisons;

        Index(int maxBits) {
            this.maxBits = maxBits;
            for (int i = 0; i < 4; i++) blocks.add(new HashMap<>());
        }

        /** Devolve a impressão parecida já guardada (ou null, e então guarda esta). */
        Long findOrAdd(long fp) {
            for (int i = 0; i < 4; i++) {
                List<Long> candidates = blocks.get(i).get(block(fp, i));
                if (candidates == null) continue;
                for (long c : candidates) {
                    comparisons++;
                    if (Long.bitCount(c ^ fp) <= maxBits) return c;
                }
            }
            for (int i = 0; i < 4; i++) blocks.get(i).computeIfAbsent(block(fp, i), k -> new ArrayList<>()).add(fp);
            return null;
        }

        private static int block(long fp, int i) {
            return (int) ((fp >>> (16 * i)) & 0xffff);
        }
    }
}
