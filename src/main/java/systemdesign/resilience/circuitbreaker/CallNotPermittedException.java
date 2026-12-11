package systemdesign.resilience.circuitbreaker;

/** Lançada (ou entregue ao fallback) quando o disjuntor está OPEN e não deixa a chamada passar. */
public final class CallNotPermittedException extends RuntimeException {

    public CallNotPermittedException(String breakerName) {
        super("circuit breaker '" + breakerName + "' está aberto", null, false, false);   // sem stack trace: é esperado e frequente
    }
}
