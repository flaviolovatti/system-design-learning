package systemdesign.casestudies.payments;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Serviço de pagamentos: recebe "cobrar o pedido X", fala com o provedor e registra o resultado no livro-razão.
 *
 * Máquina de estados de um pagamento:
 *   CRIADO → PENDENTE (enviado ao provedor) → APROVADO | RECUSADO | DESCONHECIDO
 *   DESCONHECIDO → APROVADO | RECUSADO  (só depois de CONSULTAR o provedor)
 *   APROVADO → ESTORNADO
 * Um timeout não é recusa. É "não sei": tratar como falha engana o cliente; tentar de novo sem chave cobra duas vezes.
 */
final class PaymentService {

    enum Strategy {
        /** Timeout = falha. Simples e errado: o cartão pode ter sido cobrado. */
        TIMEOUT_IS_FAILURE,
        /** Timeout → tenta de novo, sem chave de idempotência. Cobra em dobro. */
        RETRY_WITHOUT_KEY,
        /** Timeout → tenta de novo com a mesma chave. O provedor não cobra duas vezes. */
        RETRY_WITH_KEY,
        /** Timeout → DESCONHECIDO → consulta pela referência; só tenta de novo se não houver cobrança. */
        QUERY_THEN_RETRY
    }

    enum State { CRIADO, PENDENTE, APROVADO, RECUSADO, DESCONHECIDO, ESTORNADO }

    record Payment(String id, long cents, State state, int attempts) {
    }

    record Result(Payment payment, boolean replayed) {
    }

    static final String RECEBIVEIS = "provedor:a-receber", LOJA = "loja:vendas";

    private final Provider provider;
    private final Ledger ledger;
    private final Strategy strategy;
    private final int maxAttempts;
    /** Idempotência do NOSSO lado: o checkout pode reenviar o mesmo pedido (duplo clique, retry do app). */
    private final Map<String, Payment> byClientKey = new HashMap<>();
    final Map<State, Integer> finalStates = new HashMap<>();

    PaymentService(Provider provider, Ledger ledger, Strategy strategy, int maxAttempts) {
        this.provider = provider;
        this.ledger = ledger;
        this.strategy = strategy;
        this.maxAttempts = maxAttempts;
    }

    /** Ponto de entrada do checkout. A mesma {@code clientKey} devolve o mesmo pagamento, sem cobrar de novo. */
    Result pay(String clientKey, String orderId, long cents) {
        Payment existing = byClientKey.get(clientKey);
        if (existing != null) return new Result(existing, true);
        Payment p = execute(orderId, cents);
        byClientKey.put(clientKey, p);
        finalStates.merge(p.state(), 1, Integer::sum);
        return new Result(p, false);
    }

    private Payment execute(String orderId, long cents) {
        String providerKey = strategy == Strategy.RETRY_WITHOUT_KEY || strategy == Strategy.TIMEOUT_IS_FAILURE ? null : "idem-" + orderId;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Provider.Response r = provider.charge(providerKey, orderId, cents);
            switch (r.outcome()) {
                case APPROVED -> { book(orderId, cents); return new Payment(orderId, cents, State.APROVADO, attempt); }
                case DECLINED -> { return new Payment(orderId, cents, State.RECUSADO, attempt); }
                case TIMEOUT -> {
                    if (strategy == Strategy.TIMEOUT_IS_FAILURE) return new Payment(orderId, cents, State.RECUSADO, attempt);
                    if (strategy == Strategy.QUERY_THEN_RETRY) {
                        List<Provider.Charge> found = provider.find(orderId);     // estado DESCONHECIDO: perguntar antes de agir
                        if (!found.isEmpty()) { book(orderId, cents); return new Payment(orderId, cents, State.APROVADO, attempt); }
                    }
                    // RETRY_*: tenta de novo (com ou sem chave)
                }
            }
        }
        return new Payment(orderId, cents, State.DESCONHECIDO, maxAttempts);       // desistiu sem saber: vai para a conciliação
    }

    /** Cobrança aprovada: o cliente deve, o provedor vai repassar, a loja vendeu. */
    private void book(String orderId, long cents) {
        ledger.post("venda:" + orderId, "venda " + orderId,
                new Ledger.Posting(RECEBIVEIS, cents),
                new Ledger.Posting(LOJA, -cents));
    }
}
