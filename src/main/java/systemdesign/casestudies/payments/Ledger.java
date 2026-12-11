package systemdesign.casestudies.payments;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Livro-razão com partidas dobradas.
 *
 *  - Cada transação é um conjunto de lançamentos (conta, valor) cuja soma é ZERO: o dinheiro sai de uma
 *    conta e entra em outra; nunca aparece nem some. Convenção: débito positivo, crédito negativo.
 *  - O livro só cresce. Nada é editado ou apagado: para desfazer, lança-se a transação inversa (estorno).
 *  - Saldo não é um campo guardado: é a soma dos lançamentos da conta. Assim ele nunca diverge do histórico.
 *
 * Invariante verificável a qualquer momento: a soma de todos os saldos é zero.
 */
public final class Ledger {

    public record Posting(String account, long cents) {
    }

    public record Transaction(String id, String description, List<Posting> postings, String reverses) {
    }

    private final List<Transaction> journal = new ArrayList<>();
    private final Map<String, Long> balances = new HashMap<>();       // cache derivado do diário
    private final Map<String, Transaction> byId = new HashMap<>();
    private final Map<String, String> reversedBy = new HashMap<>();
    private int rejected;

    /** Lança uma transação. Recusa se a soma não for zero ou se o id já existir (lançar é idempotente por id). */
    public boolean post(String id, String description, Posting... postings) {
        return post(new Transaction(id, description, List.of(postings), null));
    }

    private boolean post(Transaction tx) {
        long sum = 0;
        for (Posting p : tx.postings()) sum += p.cents();
        if (sum != 0) {
            rejected++;
            throw new IllegalArgumentException("transação " + tx.id() + " não fecha: soma " + Money.fmt(sum));
        }
        if (byId.containsKey(tx.id())) return false;                   // já lançada: não duplica
        journal.add(tx);
        byId.put(tx.id(), tx);
        for (Posting p : tx.postings()) balances.merge(p.account(), p.cents(), Long::sum);
        return true;
    }

    /** Estorno: uma transação nova com os sinais trocados. A original continua no livro. */
    public boolean reverse(String txId, String reversalId, String description) {
        Transaction orig = byId.get(txId);
        if (orig == null || reversedBy.containsKey(txId)) return false;
        List<Posting> inv = new ArrayList<>();
        for (Posting p : orig.postings()) inv.add(new Posting(p.account(), -p.cents()));
        boolean ok = post(new Transaction(reversalId, description, inv, txId));
        if (ok) reversedBy.put(txId, reversalId);
        return ok;
    }

    public long balance(String account) {
        return balances.getOrDefault(account, 0L);
    }

    /** Recalcula o saldo somando o diário inteiro (o cache tem que bater com isto). */
    public long balanceFromJournal(String account) {
        long b = 0;
        for (Transaction t : journal) for (Posting p : t.postings()) if (p.account().equals(account)) b += p.cents();
        return b;
    }

    public long totalOfAllBalances() {
        long t = 0;
        for (long b : balances.values()) t += b;
        return t;
    }

    public Map<String, Long> balances() {
        return new LinkedHashMap<>(balances);
    }

    public List<Transaction> journal() {
        return Collections.unmodifiableList(journal);
    }

    public boolean has(String txId) {
        return byId.containsKey(txId);
    }

    public boolean isReversed(String txId) {
        return reversedBy.containsKey(txId);
    }

    public int rejected() {
        return rejected;
    }
}
