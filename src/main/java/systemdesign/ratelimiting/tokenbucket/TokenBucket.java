package systemdesign.ratelimiting.tokenbucket;

import systemdesign.ratelimiting.common.Clock;
import systemdesign.ratelimiting.common.Decision;

import java.time.Duration;

/**
 * Um único balde de tokens (um por cliente/chave).
 *
 * Regras do algoritmo:
 *  - O balde tem uma CAPACIDADE máxima de tokens (= tamanho máximo da rajada/burst).
 *  - Tokens são repostos a uma TAXA constante (tokens por segundo = vazão média permitida).
 *  - Cada requisição consome N tokens (normalmente 1). Sem tokens suficientes -> negada.
 *
 * Detalhe de implementação importante: REFILL PREGUIÇOSO (lazy refill).
 * Não existe uma thread/timer adicionando tokens a cada X ms. Em vez disso, guardamos
 * o instante do último refill e, a cada requisição, calculamos quantos tokens
 * "teriam pingado" desde então:
 *
 *      tokens = min(capacidade, tokens + tempoDecorrido * taxa)
 *
 * Isso custa O(1) por requisição e zero recursos quando o cliente está ocioso —
 * essencial quando existem milhões de baldes (um por usuário).
 */
public final class TokenBucket {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final long capacity;
    private final double refillTokensPerSecond;
    private final Clock clock;

    // Estado mutável — protegido pelo lock do objeto (synchronized).
    private double tokens;          // double: permite frações (ex.: 0.5 token após 500ms a 1 token/s)
    private long lastRefillNanos;

    public TokenBucket(long capacity, double refillTokensPerSecond, Clock clock) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity deve ser > 0");
        if (refillTokensPerSecond <= 0) throw new IllegalArgumentException("refill rate deve ser > 0");
        this.capacity = capacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
        this.clock = clock;
        this.tokens = capacity;                 // começa cheio: o cliente pode fazer uma rajada inicial
        this.lastRefillNanos = clock.nanoTime();
    }

    /**
     * Tenta consumir {@code permits} tokens. Operação atômica: refill + verificação + consumo
     * acontecem dentro do mesmo lock, então duas threads nunca gastam o mesmo token.
     */
    public synchronized Decision tryConsume(int permits) {
        if (permits <= 0 || permits > capacity) {
            throw new IllegalArgumentException("permits deve estar entre 1 e " + capacity);
        }

        refill();                                       // passo 1: repõe o que pingou desde a última vez

        if (tokens >= permits) {                        // passo 2: há tokens suficientes?
            tokens -= permits;                          // passo 3a: consome e libera
            return Decision.allow((long) Math.floor(tokens));
        }

        // passo 3b: nega e calcula quando haverá tokens suficientes (vira o header Retry-After)
        double missing = permits - tokens;
        long waitNanos = (long) Math.ceil(missing / refillTokensPerSecond * NANOS_PER_SECOND);
        return Decision.deny((long) Math.floor(tokens), Duration.ofNanos(waitNanos));
    }

    /** Tokens disponíveis agora (já considerando o refill). Útil para observabilidade. */
    public synchronized double availableTokens() {
        refill();
        return tokens;
    }

    public long capacity() {
        return capacity;
    }

    private void refill() {
        long now = clock.nanoTime();
        long elapsed = now - lastRefillNanos;
        if (elapsed <= 0) return;

        double newTokens = elapsed / NANOS_PER_SECOND * refillTokensPerSecond;
        tokens = Math.min(capacity, tokens + newTokens);   // nunca passa da capacidade
        lastRefillNanos = now;
    }
}
