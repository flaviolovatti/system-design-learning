package systemdesign.resilience.retry;

/**
 * ORÇAMENTO DE RETRIES — limita os retries a uma fração das requisições originais.
 *
 * É um token bucket (exemplo 01) aplicado aos retries:
 *   - cada requisição ORIGINAL deposita {@code ratio} tokens (ex.: 0,1);
 *   - cada RETRY gasta 1 token; sem token, o retry não acontece.
 *
 * Com ratio = 0,1, no longo prazo há no máximo 1 retry para cada 10 requisições: os retries
 * podem aumentar a carga em 10%, nunca em 200%. Em dia normal, com falhas esporádicas, sempre
 * há saldo. Numa falha geral, o saldo acaba rápido e o serviço para de se repetir, que é
 * exatamente o que evita a tempestade de retries.
 *
 * O saldo inicial e o teto permitem uma rajada de retries depois de um período calmo.
 * (Finagle, gRPC e Envoy têm mecanismos equivalentes.)
 */
public final class RetryBudget {

    private final double ratio;
    private final double maxTokens;
    private double tokens;
    private long granted, denied;

    public RetryBudget(double ratio, double initialTokens, double maxTokens) {
        this.ratio = ratio;
        this.maxTokens = maxTokens;
        this.tokens = Math.min(initialTokens, maxTokens);
    }

    /** Chamado uma vez por requisição original. */
    public synchronized void deposit() {
        tokens = Math.min(maxTokens, tokens + ratio);
    }

    /** Chamado antes de cada retry. */
    public synchronized boolean tryWithdraw() {
        if (tokens >= 1) {
            tokens -= 1;
            granted++;
            return true;
        }
        denied++;
        return false;
    }

    public synchronized long granted() {
        return granted;
    }

    public synchronized long denied() {
        return denied;
    }
}
