package systemdesign.caching.cachecluster;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Detecção de chaves quentes no próprio cliente (exemplo 23): um Count-Min por cliente,
 * zerado a cada janela de 1 s. Uma chave vira "quente" quando a estimativa passa de
 * {@code phi} dos pedidos da janela (e de um mínimo absoluto). A marca dura {@code stickyMs}
 * depois da última confirmação; cada cliente guarda no máximo {@code maxHot} chaves marcadas.
 */
final class HotKeyDetector {

    static final int DEPTH = 4;
    final int width;
    final int clients;
    final double phi;
    final int minCount;
    final int windowMs = 1000;
    final int stickyMs = 5000;
    final int maxHot = 16;

    private final int[] sketch;          // clients × DEPTH × width
    private final int[] winStart, winCount;
    private final int[] hotKey, hotUntil, l1Exp;   // clients × maxHot
    /** Primeiro instante em que cada chave foi marcada por cada cliente: chave → [quantos clientes, 1ª vez]. */
    final Map<Integer, int[]> flaggedBy = new HashMap<>();
    private final Map<Integer, BitSet> who = new HashMap<>();

    HotKeyDetector(int clients, int width, double phi, int minCount) {
        this.clients = clients;
        this.width = width;
        this.phi = phi;
        this.minCount = minCount;
        sketch = new int[clients * DEPTH * width];
        winStart = new int[clients];
        winCount = new int[clients];
        hotKey = new int[clients * maxHot];
        hotUntil = new int[clients * maxHot];
        l1Exp = new int[clients * maxHot];
        Arrays.fill(hotKey, -1);
    }

    /** Bytes do detector em cada cliente. */
    int bytesPerClient() {
        return DEPTH * width * 4 + maxHot * 12;
    }

    private int h(int key, int row) {
        long x = key * 0x9E3779B97F4A7C15L + row * 0xC2B2AE3D27D4EB4FL;
        x ^= x >>> 31;
        x *= 0xBF58476D1CE4E5B9L;
        x ^= x >>> 29;
        return (int) ((x & 0x7FFFFFFF) % width);
    }

    /** Conta o pedido e diz se a chave está marcada como quente neste cliente. */
    boolean observe(int client, int key, int now) {
        if (now - winStart[client] >= windowMs) {
            Arrays.fill(sketch, client * DEPTH * width, (client + 1) * DEPTH * width, 0);
            winStart[client] = now - (now - winStart[client]) % windowMs;
            winCount[client] = 0;
        }
        winCount[client]++;
        int est = Integer.MAX_VALUE, base = client * DEPTH * width;
        for (int r = 0; r < DEPTH; r++) {
            int i = base + r * width + h(key, r);
            est = Math.min(est, ++sketch[i]);
        }
        int slot = find(client, key, now);
        if (est >= minCount && est >= phi * winCount[client]) {
            if (slot < 0) slot = flag(client, key, now);
            if (slot >= 0) hotUntil[client * maxHot + slot] = now + stickyMs;
        }
        return slot >= 0;
    }

    private int find(int client, int key, int now) {
        int b = client * maxHot;
        for (int i = 0; i < maxHot; i++) if (hotKey[b + i] == key && hotUntil[b + i] > now) return i;
        return -1;
    }

    private int flag(int client, int key, int now) {
        int b = client * maxHot;
        for (int i = 0; i < maxHot; i++) {
            if (hotKey[b + i] < 0 || hotUntil[b + i] <= now) {
                hotKey[b + i] = key;
                l1Exp[b + i] = 0;
                int[] f = flaggedBy.computeIfAbsent(key, k -> new int[] {0, now, -1});
                BitSet w = who.computeIfAbsent(key, k -> new BitSet(clients));
                if (!w.get(client)) {                  // conta cada cliente uma vez só
                    w.set(client);
                    f[0]++;
                }
                if (f[0] * 2 >= clients && f[2] < 0) f[2] = now;   // metade dos clientes já marcou
                return i;
            }
        }
        return -1;
    }

    int l1Get(int client, int key) {
        int b = client * maxHot;
        for (int i = 0; i < maxHot; i++) if (hotKey[b + i] == key) return l1Exp[b + i];
        return 0;
    }

    void l1Put(int client, int key, int exp) {
        int b = client * maxHot;
        for (int i = 0; i < maxHot; i++) if (hotKey[b + i] == key) l1Exp[b + i] = exp;
    }
}
