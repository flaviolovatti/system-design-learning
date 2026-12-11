package systemdesign.casestudies.notifications;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * Deduplicação por chave de idempotência com prazo (TTL).
 *
 * A fila que entrega os eventos é "pelo menos uma vez" (exemplos 13 e 14): o mesmo evento pode chegar
 * duas vezes. A chave é (evento, usuário, canal). Se já foi vista dentro do TTL, a notificação não sai.
 * Num sistema real, isso é um SET NX com expiração no Redis; aqui, um mapa com fila de expiração.
 */
final class DedupStore {

    private final long ttlMs;
    private final Map<String, Long> seen = new HashMap<>();
    private final ArrayDeque<Object[]> expiry = new ArrayDeque<>();
    int peakEntries;

    DedupStore(long ttlMs) {
        this.ttlMs = ttlMs;
    }

    /** true se a chave é nova (pode enviar); false se é duplicata dentro do TTL. */
    boolean firstTime(String key, long nowMs) {
        while (!expiry.isEmpty() && (long) expiry.peekFirst()[1] <= nowMs) {
            Object[] e = expiry.pollFirst();
            Long at = seen.get((String) e[0]);
            if (at != null && at + ttlMs <= nowMs) seen.remove((String) e[0]);
        }
        Long at = seen.get(key);
        if (at != null && at + ttlMs > nowMs) return false;
        seen.put(key, nowMs);
        expiry.addLast(new Object[]{key, nowMs + ttlMs});
        peakEntries = Math.max(peakEntries, seen.size());
        return true;
    }
}
