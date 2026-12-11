package systemdesign.casestudies.payments;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Provedor de pagamentos externo simulado (o adquirente, o "Stripe" da história).
 *
 * O que torna pagamentos difíceis está aqui: a cobrança acontece do lado DELE. Quando a resposta se perde
 * (timeout), quem chamou não sabe se o cartão foi cobrado. As duas defesas que o provedor oferece:
 *  - chave de idempotência: a mesma chave devolve a MESMA resposta e não cobra de novo;
 *  - consulta pela referência do lojista: "você cobrou o pedido X?".
 */
final class Provider {

    enum Outcome { APPROVED, DECLINED, TIMEOUT }

    record Charge(String chargeId, String reference, long cents) {
    }

    record Response(Outcome outcome, String chargeId) {
    }

    private final Random rng;
    double timeoutRate;       // a cobrança é feita, mas a resposta não chega
    double declineRate;
    private final Map<String, Response> byKey = new HashMap<>();
    final List<Charge> charges = new ArrayList<>();
    private final Map<String, List<Charge>> byReference = new HashMap<>();
    int calls;
    private int seq;

    Provider(long seed, double timeoutRate, double declineRate) {
        this.rng = new Random(seed);
        this.timeoutRate = timeoutRate;
        this.declineRate = declineRate;
    }

    /** Cobra. Com {@code idempotencyKey}, uma chave repetida devolve a resposta guardada e não cobra de novo. */
    Response charge(String idempotencyKey, String reference, long cents) {
        calls++;
        if (idempotencyKey != null && byKey.containsKey(idempotencyKey)) {
            Response stored = byKey.get(idempotencyKey);
            // a resposta guardada é devolvida; desta vez ela pode chegar (ou se perder de novo)
            return rng.nextDouble() < timeoutRate ? new Response(Outcome.TIMEOUT, null) : stored;
        }
        Response real;
        if (rng.nextDouble() < declineRate) {
            real = new Response(Outcome.DECLINED, null);
        } else {
            Charge c = new Charge("ch_" + (++seq), reference, cents);
            charges.add(c);
            byReference.computeIfAbsent(reference, r -> new ArrayList<>()).add(c);
            real = new Response(Outcome.APPROVED, c.chargeId());
        }
        if (idempotencyKey != null) byKey.put(idempotencyKey, real);
        return rng.nextDouble() < timeoutRate ? new Response(Outcome.TIMEOUT, null) : real;   // o cartão já foi cobrado
    }

    /** Consulta pela referência do lojista. Consultar não cobra nada. */
    List<Charge> find(String reference) {
        calls++;
        return byReference.getOrDefault(reference, List.of());
    }

    /** Extrato do dia, para a conciliação. */
    List<Charge> statement() {
        return List.copyOf(charges);
    }

    /** Para a demo injetar uma divergência no extrato. */
    void tamper(int index, long newCents) {
        Charge c = charges.get(index);
        charges.set(index, new Charge(c.chargeId(), c.reference(), newCents));
    }
}
