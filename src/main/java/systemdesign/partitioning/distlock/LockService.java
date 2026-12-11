package systemdesign.partitioning.distlock;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Serviço de lock com LEASE e FENCING TOKEN.
 *
 * Pense nele como o etcd ou o ZooKeeper: um serviço replicado com consenso (exemplo 11), que
 * se comporta como uma única máquina correta. Mesmo assim, locks distribuídos têm armadilhas,
 * porque o problema não está no serviço, e sim nos CLIENTES: eles pausam, caem e têm relógios.
 *
 *  LEASE: o lock tem prazo (TTL). Se o dono morrer, o lock se libera sozinho quando o prazo
 *  acabar. Sem prazo, um cliente morto prenderia o recurso para sempre.
 *
 *  FENCING TOKEN: cada aquisição recebe um número que só cresce (no etcd, a revision; no
 *  ZooKeeper, o zxid; no Chubby, o "sequencer"). O recurso protegido guarda o maior token já
 *  visto e recusa operações com token menor. É a única defesa real contra um dono antigo que
 *  "acordou" depois de perder o lease sem saber (ver {@link FencedStorage}).
 *
 *  RELEASE SEGURO: só libera se quem pede ainda é o dono (compare-and-delete). Um DEL cego
 *  libera o lock de OUTRO cliente quando o seu já tinha expirado (Cenário 3).
 */
public final class LockService {

    /** Um lock concedido. O token é o fencing token. */
    public record Lease(String resource, String owner, long token, long expiresAt) {}

    private final LongSupplier now;
    private final boolean safeRelease;
    private final Consumer<String> log;
    private final Map<String, Lease> locks = new HashMap<>();
    private long nextToken = 33;                 // começa em 33 em homenagem ao diagrama do Kleppmann

    public LockService(LongSupplier now, boolean safeRelease, Consumer<String> log) {
        this.now = now;
        this.safeRelease = safeRelease;
        this.log = log;
    }

    /** SET resource owner NX PX ttl: concede se estiver livre (ou expirado). */
    public synchronized Optional<Lease> tryAcquire(String resource, String owner, long ttlMs) {
        Lease cur = current(resource);
        if (cur != null) {
            log.accept(String.format("t=%,6d  %s pede %s → ocupado por %s (token %d, expira em t=%,d)",
                    now.getAsLong(), owner, resource, cur.owner(), cur.token(), cur.expiresAt()));
            return Optional.empty();
        }
        Lease l = new Lease(resource, owner, nextToken++, now.getAsLong() + ttlMs);
        locks.put(resource, l);
        log.accept(String.format("t=%,6d  %s ADQUIRE %s · token %d · lease até t=%,d", now.getAsLong(), owner, resource, l.token(), l.expiresAt()));
        return Optional.of(l);
    }

    /** Estende o lease, se ainda for do mesmo dono e não tiver expirado. */
    public synchronized Optional<Lease> renew(Lease lease, long ttlMs) {
        Lease cur = current(lease.resource());
        if (cur == null || cur.token() != lease.token()) {
            log.accept(String.format("t=%,6d  %s tenta renovar token %d → PERDEU o lock", now.getAsLong(), lease.owner(), lease.token()));
            return Optional.empty();
        }
        Lease renewed = new Lease(cur.resource(), cur.owner(), cur.token(), now.getAsLong() + ttlMs);
        locks.put(cur.resource(), renewed);
        return Optional.of(renewed);
    }

    public synchronized void release(Lease lease) {
        Lease cur = current(lease.resource());
        if (cur == null) return;
        if (safeRelease && cur.token() != lease.token()) {           // compare-and-delete
            log.accept(String.format("t=%,6d  %s libera token %d → ignorado: o lock agora é de %s (token %d)",
                    now.getAsLong(), lease.owner(), lease.token(), cur.owner(), cur.token()));
            return;
        }
        locks.remove(lease.resource());                                // DEL cego (se !safeRelease)
        log.accept(String.format("t=%,6d  %s LIBERA %s%s", now.getAsLong(), lease.owner(), lease.resource(),
                cur.token() != lease.token() ? "  ← mas o lock era de " + cur.owner() + " (token " + cur.token() + ")!" : ""));
    }

    /** Dono atual, considerando expiração (verificada de forma preguiçosa, no relógio do SERVIÇO). */
    private Lease current(String resource) {
        Lease l = locks.get(resource);
        if (l != null && now.getAsLong() >= l.expiresAt()) {
            locks.remove(resource);
            log.accept(String.format("t=%,6d  lease de %s (token %d) EXPIROU", l.expiresAt(), l.owner(), l.token()));
            return null;
        }
        return l;
    }
}
