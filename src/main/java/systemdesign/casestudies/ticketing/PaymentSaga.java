package systemdesign.casestudies.ticketing;

import java.util.Random;

/**
 * Reserva → pagamento → confirmação, como uma saga (exemplo 15): se o pagamento falha, a compensação solta o assento.
 *
 * O que decide a qualidade é o caso do meio: o pagamento NÃO respondeu (timeout). Pode ter cobrado ou não.
 *  - ESPERAR_O_HOLD:  não compensa nada; o assento só volta quando a reserva vence.
 *  - SOLTAR_NA_HORA:  recusado ou timeout soltam o assento imediatamente. Rápido, e às vezes errado: se o timeout
 *                     tinha cobrado, o lugar vai para outro e o primeiro cliente pagou por nada.
 *  - CONSULTAR:       recusado solta na hora; no timeout, pergunta ao serviço de pagamento pela chave de
 *                     idempotência da transação (exemplo 41) e só então confirma ou solta.
 *
 * A demanda é maior que a oferta: todo assento solto é revendido em seguida.
 */
final class PaymentSaga {

    enum Strategy { ESPERAR_O_HOLD, SOLTAR_NA_HORA, CONSULTAR }

    record Result(Strategy strategy, double idleSeatMinutes, int paidWithoutSeat, int confirmed, double p99ResolveS) {
    }

    static final double HOLD_S = 600, TIMEOUT_S = 30, STATUS_QUERY_S = 60;

    private PaymentSaga() {
    }

    static Result run(Strategy s, int holds, long seed) {
        Random rnd = new Random(seed);
        double idle = 0;
        int paidWithoutSeat = 0, confirmed = 0;
        double[] resolve = new double[holds];
        for (int i = 0; i < holds; i++) {
            double r = rnd.nextDouble();
            double respondsAt = 2 + rnd.nextDouble() * 18;          // aprovado ou recusado em 2 a 20 s
            boolean charged;
            double seatBackAt = -1;                                  // quando o assento volta para a venda (se voltar)
            if (r < 0.88) {                                          // aprovado
                confirmed++;
                resolve[i] = respondsAt;
                continue;
            } else if (r < 0.96) {                                   // recusado
                charged = false;
                seatBackAt = s == Strategy.ESPERAR_O_HOLD ? HOLD_S : respondsAt;
                resolve[i] = seatBackAt;
            } else {                                                 // timeout: metade cobrou de verdade
                charged = rnd.nextBoolean();
                switch (s) {
                    case ESPERAR_O_HOLD -> seatBackAt = HOLD_S;
                    case SOLTAR_NA_HORA -> seatBackAt = TIMEOUT_S;
                    case CONSULTAR -> seatBackAt = charged ? -1 : TIMEOUT_S + STATUS_QUERY_S;
                }
                if (s == Strategy.CONSULTAR && charged) {
                    confirmed++;                                     // a consulta mostrou que cobrou: confirma
                    resolve[i] = TIMEOUT_S + STATUS_QUERY_S;
                    continue;
                }
                resolve[i] = seatBackAt;
                if (charged) paidWithoutSeat++;                     // o lugar foi revendido, mas o cliente pagou: estorno
            }
            if (seatBackAt > 0) idle += seatBackAt / 60;             // minutos com o assento parado sem virar venda
        }
        java.util.Arrays.sort(resolve);
        return new Result(s, idle, paidWithoutSeat, confirmed, resolve[(int) (0.99 * holds)]);
    }
}
