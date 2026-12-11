package systemdesign.messaging.eventsourcing;

import systemdesign.messaging.eventsourcing.Events.ContaAberta;
import systemdesign.messaging.eventsourcing.Events.Depositado;
import systemdesign.messaging.eventsourcing.Events.Event;
import systemdesign.messaging.eventsourcing.Events.Sacado;
import systemdesign.messaging.eventsourcing.Events.DepositadoV1;

import java.util.List;

/**
 * O agregado "conta": o LADO DE ESCRITA do CQRS.
 *
 * Duas responsabilidades, bem separadas:
 *   decidir  (comando → eventos)  valida regras de negócio usando o estado atual; não altera nada.
 *   aplicar  (evento → estado)    muda o estado; nunca valida nem falha: o evento já aconteceu.
 *
 * O estado não é gravado em lugar nenhum: ele é reconstruído aplicando os eventos do stream em
 * ordem (rehydrate). Para streams longos, parte-se de um snapshot.
 */
final class Account {

    static final class DomainException extends RuntimeException {
        DomainException(String m) { super(m, null, false, false); }
    }

    private String holder;
    private boolean open;
    private long balance;
    private long version;           // quantos eventos já foram aplicados
    long eventsApplied;             // para medir o custo da reconstrução

    // ---------------------------------------------------------------- decidir

    List<Event> openAccount(String titular) {
        if (open) throw new DomainException("conta já aberta");
        return List.of(new ContaAberta(titular));
    }

    List<Event> deposit(long centavos, String descricao) {
        if (!open) throw new DomainException("conta não existe");
        if (centavos <= 0) throw new DomainException("valor deve ser positivo");
        return List.of(new Depositado(centavos, descricao));
    }

    List<Event> withdraw(long centavos, String descricao) {
        if (!open) throw new DomainException("conta não existe");
        if (centavos > balance) throw new DomainException(String.format("saldo insuficiente (saldo R$ %s, saque R$ %s)", money(balance), money(centavos)));
        return List.of(new Sacado(centavos, descricao));
    }

    // ---------------------------------------------------------------- aplicar

    void apply(Event raw) {
        Event e = Events.Upcaster.upcast(raw);
        switch (e) {
            case ContaAberta a -> { holder = a.titular(); open = true; }
            case Depositado d -> balance += d.centavos();
            case Sacado s -> balance -= s.centavos();
            case DepositadoV1 v1 -> throw new IllegalStateException("upcaster deveria ter convertido " + v1);
        }
        version++;
        eventsApplied++;
    }

    static Account rehydrate(List<EventStore.Stored> events) {
        Account a = new Account();
        events.forEach(s -> a.apply(s.event()));
        return a;
    }

    /** Estado a partir de um snapshot (versão + saldo), sem passar pelos eventos antigos. */
    static Account fromSnapshot(Snapshot s) {
        Account a = new Account();
        a.holder = s.holder();
        a.open = true;
        a.balance = s.balance();
        a.version = s.version();
        return a;
    }

    record Snapshot(long version, long balance, String holder) {}

    Snapshot snapshot() {
        return new Snapshot(version, balance, holder);
    }

    long balance() { return balance; }

    long version() { return version; }

    String holder() { return holder; }

    static String money(long centavos) {
        return String.format("%,.2f", centavos / 100.0);
    }
}
