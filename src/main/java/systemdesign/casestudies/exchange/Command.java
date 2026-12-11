package systemdesign.casestudies.exchange;

/**
 * Uma entrada do log do sequenciador: nova ordem ou cancelamento.
 * O número de sequência é a ordem oficial dos acontecimentos: quem tem o menor seq chegou primeiro.
 */
public record Command(long seq, Kind kind, long orderId, Order.Side side, Order.Type type, long price, long qty, int account) {

    public enum Kind { NEW, CANCEL }

    static Command order(long seq, long id, Order.Side side, Order.Type type, long price, long qty, int account) {
        return new Command(seq, Kind.NEW, id, side, type, price, qty, account);
    }

    static Command cancel(long seq, long id) {
        return new Command(seq, Kind.CANCEL, id, null, null, 0, 0, 0);
    }

    Command withSeq(long newSeq) {
        return new Command(newSeq, kind, orderId, side, type, price, qty, account);
    }
}
