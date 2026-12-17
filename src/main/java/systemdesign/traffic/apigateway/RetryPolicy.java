package systemdesign.traffic.apigateway;

import java.util.HashSet;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * Retry no gateway: quando é seguro repetir uma requisição.
 *
 * Premissas por tentativa (sorteio com semente fixa, independente entre tentativas):
 * 2% falham antes de chegar ao serviço (conexão recusada: nada foi executado);
 * 3% são executadas, mas a resposta se perde (timeout do gateway depois do commit).
 * Retry = no máximo 1 nova tentativa.
 */
public final class RetryPolicy {

    public enum Policy {
        NONE("sem retry"),
        ALL("retry em toda falha"),
        IDEMPOTENT_ONLY("retry só em GET/PUT/DELETE; POST só se não conectou"),
        IDEMPOTENCY_KEY("retry em toda falha + Idempotency-Key no POST");
        final String label;
        Policy(String l) { label = l; }
        public String label() { return label; }
    }

    public record Result(int ok, int failed, int duplicates, int attempts) { }

    static final double P_REFUSED = 0.02, P_LOST = 0.03;

    /** post = true simula POST /pagamentos (não idempotente); false simula GET /pedidos/{id}. */
    public static Result run(Policy p, boolean post, int n, long seed) {
        SplittableRandom rnd = new SplittableRandom(seed);
        int ok = 0, failed = 0, dup = 0, attempts = 0;
        for (int i = 0; i < n; i++) {
            Set<String> keysSeen = new HashSet<>();
            int executed = 0;
            boolean success = false;
            for (int a = 0; a < 2; a++) {
                attempts++;
                double u = rnd.nextDouble();
                boolean refused = u < P_REFUSED, lost = !refused && u < P_REFUSED + P_LOST;
                if (!refused) {
                    // o serviço executa; com Idempotency-Key, a segunda execução devolve o resultado guardado
                    if (p != Policy.IDEMPOTENCY_KEY || !post || keysSeen.add("req-" + i)) executed++;
                }
                if (!refused && !lost) { success = true; break; }
                boolean retry = switch (p) {
                    case NONE -> false;
                    case ALL, IDEMPOTENCY_KEY -> true;
                    case IDEMPOTENT_ONLY -> !post || refused;
                };
                if (!retry) break;
            }
            if (success) ok++; else failed++;
            if (post && executed > 1) dup++;
        }
        return new Result(ok, failed, dup, attempts);
    }
}
