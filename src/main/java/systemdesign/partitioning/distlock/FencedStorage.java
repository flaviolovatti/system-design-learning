package systemdesign.partitioning.distlock;

import java.util.HashMap;
import java.util.Map;

/**
 * O recurso protegido pelo lock (um arquivo, uma tabela, um bucket).
 *
 * O lock sozinho não protege nada: ele é só um acordo entre clientes. Quem pode recusar uma
 * operação atrasada é o próprio recurso, se ele receber o fencing token junto:
 *
 *   NONE        aceita tudo (o recurso não sabe que existe lock)
 *   WRITES      guarda o maior token visto nas escritas e recusa escritas com token menor
 *   READ_WRITE  também registra o token nas LEITURAS. Sem isso, um dono novo que só leu (e ainda
 *               não escreveu) não "avisa" o recurso, e uma escrita do dono antigo ainda passa
 *               (Cenário 5 do demo mostra a diferença).
 */
public final class FencedStorage {

    public enum Fencing { NONE, WRITES, READ_WRITE }

    /** Operação recusada: o token é mais velho que o maior já visto. */
    public static final class StaleTokenException extends RuntimeException {
        StaleTokenException(long token, long max) {
            super("token " + token + " recusado: o maior já visto é " + max, null, false, false);
        }
    }

    private final Fencing fencing;
    private final Map<String, Integer> data = new HashMap<>();
    private long maxToken;
    long accepted, rejected;

    public FencedStorage(Fencing fencing) {
        this.fencing = fencing;
    }

    public synchronized int read(String key, long token) {
        if (fencing == Fencing.READ_WRITE) check(token);
        return data.getOrDefault(key, 0);
    }

    public synchronized void write(String key, int value, long token) {
        if (fencing != Fencing.NONE) check(token);
        data.put(key, value);
        accepted++;
    }

    private void check(long token) {
        if (token < maxToken) {
            rejected++;
            throw new StaleTokenException(token, maxToken);
        }
        maxToken = token;
    }

    public synchronized int get(String key) {
        return data.getOrDefault(key, 0);
    }
}
