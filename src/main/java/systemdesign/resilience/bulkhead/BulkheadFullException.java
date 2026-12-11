package systemdesign.resilience.bulkhead;

/** O compartimento está cheio: a chamada foi recusada sem tocar a dependência. */
public final class BulkheadFullException extends RuntimeException {

    public BulkheadFullException(String name, int limit) {
        super("bulkhead '" + name + "' cheio (limite " + limit + ")", null, false, false);
    }
}
