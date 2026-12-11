package systemdesign.ratelimiting.common;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Simula a borda do sistema (API Gateway / middleware HTTP), onde o rate limiter
 * normalmente fica: ANTES do backend, para que requisições excedentes sejam
 * rejeitadas barato, sem gastar CPU/banco do serviço protegido.
 */
public final class ApiGateway {

    public record Request(String clientId, String path) {}

    public record Response(int status, String body, Map<String, String> headers) {
        @Override
        public String toString() {
            return status + " " + body + " " + headers;
        }
    }

    private final RateLimiter rateLimiter;
    private final Function<Request, String> backend;

    public ApiGateway(RateLimiter rateLimiter, Function<Request, String> backend) {
        this.rateLimiter = rateLimiter;
        this.backend = backend;
    }

    public Response handle(Request request) {
        Decision decision = rateLimiter.tryAcquire(request.clientId());

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-RateLimit-Limit", String.valueOf(rateLimiter.limit()));
        headers.put("X-RateLimit-Remaining", String.valueOf(decision.remaining()));

        if (!decision.allowed()) {
            // RFC 9110: Retry-After em segundos inteiros, arredondando para cima.
            long retrySeconds = (long) Math.ceil(decision.retryAfter().toMillis() / 1000.0);
            headers.put("Retry-After", String.valueOf(retrySeconds));
            return new Response(429, "Too Many Requests", headers);   // backend nem é chamado
        }

        return new Response(200, backend.apply(request), headers);
    }
}
