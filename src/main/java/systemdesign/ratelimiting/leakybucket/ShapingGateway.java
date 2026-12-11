package systemdesign.ratelimiting.leakybucket;

import systemdesign.ratelimiting.common.ApiGateway.Request;
import systemdesign.ratelimiting.common.ApiGateway.Response;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Gateway que SUAVIZA o tráfego em vez de só cortar: usa o LeakyBucketQueue para saber
 * quando cada requisição pode ir ao backend e agenda o encaminhamento para esse instante.
 *
 * A resposta é assíncrona (CompletableFuture): o cliente fica esperando enquanto a
 * requisição está na fila. Em produção a fila custa conexões abertas e memória,
 * então ela precisa ser pequena e ter um timeout.
 */
public final class ShapingGateway {

    private final LeakyBucketQueue queue;
    private final ScheduledExecutorService scheduler;
    private final Function<Request, String> backend;

    public ShapingGateway(LeakyBucketQueue queue, ScheduledExecutorService scheduler,
                          Function<Request, String> backend) {
        this.queue = queue;
        this.scheduler = scheduler;
        this.backend = backend;
    }

    public CompletableFuture<Response> handle(Request request) {
        LeakyBucketQueue.Admission admission = queue.offer(request.clientId());

        if (!admission.accepted()) {
            return CompletableFuture.completedFuture(
                    new Response(429, "Too Many Requests (fila cheia)",
                            Map.of("X-Queue-Capacity", String.valueOf(queue.queueCapacity()))));
        }

        CompletableFuture<Response> result = new CompletableFuture<>();
        scheduler.schedule(() -> {
            try {
                result.complete(new Response(200, backend.apply(request),
                        Map.of("X-Queued-Ms", String.valueOf(admission.delay().toMillis()))));
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        }, admission.delay().toNanos(), TimeUnit.NANOSECONDS);
        return result;
    }
}
