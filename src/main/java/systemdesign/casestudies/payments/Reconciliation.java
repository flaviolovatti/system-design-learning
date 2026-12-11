package systemdesign.casestudies.payments;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Conciliação: comparar o que NÓS achamos que aconteceu (livro-razão) com o que o provedor diz que aconteceu
 * (extrato), transação por transação, pela referência do pedido.
 *
 * É a última rede de proteção: pega o que idempotência e consultas não pegaram (timeouts que viraram
 * "recusado", bugs, taxas inesperadas). Roda todo dia, e cada divergência vira um caso para resolver.
 */
final class Reconciliation {

    record Diff(String reference, String kind, long oursCents, long theirsCents) {
    }

    static List<Diff> run(Map<String, Long> ours, List<Provider.Charge> statement) {
        Map<String, Long> theirs = new HashMap<>();
        for (Provider.Charge c : statement) theirs.merge(c.reference(), c.cents(), Long::sum);
        List<Diff> diffs = new ArrayList<>();
        for (Map.Entry<String, Long> e : theirs.entrySet()) {
            Long o = ours.get(e.getKey());
            if (o == null) diffs.add(new Diff(e.getKey(), "cobrado no provedor, sem registro nosso", 0, e.getValue()));
            else if (!o.equals(e.getValue())) diffs.add(new Diff(e.getKey(), "valor diferente", o, e.getValue()));
        }
        for (Map.Entry<String, Long> e : ours.entrySet()) {
            if (!theirs.containsKey(e.getKey())) diffs.add(new Diff(e.getKey(), "registrado por nós, sem cobrança no provedor", e.getValue(), 0));
        }
        diffs.sort((a, b) -> a.reference().compareTo(b.reference()));
        return diffs;
    }
}
