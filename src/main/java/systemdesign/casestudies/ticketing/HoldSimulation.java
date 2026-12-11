package systemdesign.casestudies.ticketing;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Reserva temporária (hold): o assento fica separado por H minutos enquanto a pessoa paga.
 *
 * Sem hold, dois compradores podiam pagar pelo mesmo lugar. Com hold, o lugar fica preso também para quem desiste:
 * 30% dos que reservam nunca pagam. O hold vence e o lugar volta para a venda, mas até lá a página diz "esgotado"
 * para quem chega. Hold curto devolve lugares cedo e pega desprevenido quem paga devagar; hold longo segura lugares
 * de quem já foi embora.
 *
 * A expiração usa uma roda de tempo com um balde por segundo (a ideia do exemplo 31): agendar e cancelar um hold é
 * O(1), e a cada segundo só o balde que venceu é visitado.
 */
final class HoldSimulation {

    record Result(double holdMin, int soldAt10, int soldAt20, int soldAt42, int turnedAwayWhileHeld,
                  int latePayments, int lateRefunds, int resoldAfterExpiry) {
    }

    /** Roda de tempo mínima: um balde por segundo de vencimento. */
    static final class ExpiryWheel {
        private final Map<Long, List<int[]>> buckets = new HashMap<>();

        void schedule(long expireSecond, int seat, int holdId) {
            buckets.computeIfAbsent(expireSecond, k -> new ArrayList<>()).add(new int[]{seat, holdId});
        }

        List<int[]> due(long second) {
            List<int[]> b = buckets.remove(second);
            return b == null ? List.of() : b;
        }
    }

    static final int SEATS = 50_000;

    private HoldSimulation() {
    }

    /**
     * 150 mil compradores nos 2 primeiros minutos; depois, 20 por segundo continuam tentando por 40 minutos.
     * 70% pagam entre 1 e 6 minutos depois de reservar; 30% desistem sem avisar.
     */
    static Result run(double holdMin, long seed) {
        Random rnd = new Random(seed);
        EventLoop loop = new EventLoop();
        ExpiryWheel wheel = new ExpiryWheel();
        int[] state = new int[SEATS];          // 0 livre, 1 em hold, 2 vendido
        int[] holdOf = new int[SEATS];         // qual hold está no assento agora
        int[] nextFree = {0};                  // os livres são reaproveitados por uma pilha
        int[] freeStack = new int[SEATS];
        int[] freeTop = {0};
        int[] soldCount = {0}, holdSeq = {0}, abandonedHeld = {0};
        int[] turnedAwayWhileHeld = {0}, latePayments = {0}, lateRefunds = {0}, resold = {0};
        boolean[] abandonedHold = new boolean[400_000];
        boolean[] wasReleased = new boolean[SEATS];
        int[] soldAt = new int[43];
        for (int m : new int[]{10, 20, 42}) loop.at(m * 60_000.0 - 1, () -> soldAt[(int) Math.round(loop.now / 60_000)] = soldCount[0]);
        long holdMs = (long) (holdMin * 60_000);

        Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            long sec = (long) (loop.now / 1000);
            for (int[] h : wheel.due(sec)) {
                int seat = h[0], id = h[1];
                if (state[seat] == 1 && holdOf[seat] == id) {      // ainda é o mesmo hold: venceu sem pagamento
                    state[seat] = 0;
                    freeStack[freeTop[0]++] = seat;
                    wasReleased[seat] = true;
                    if (abandonedHold[id]) abandonedHeld[0]--;
                }
            }
            if (loop.now < 45 * 60_000) loop.after(1000, tick[0]);
        };
        loop.at(0, tick[0]);

        Runnable buy = () -> {
            int seat = -1;
            while (freeTop[0] > 0 && seat < 0) {
                int candidate = freeStack[--freeTop[0]];
                if (state[candidate] == 0) seat = candidate;           // pode ter sido confirmado por um pagamento atrasado
            }
            if (seat < 0 && nextFree[0] < SEATS) seat = nextFree[0]++;
            if (seat < 0) {
                if (abandonedHeld[0] > 0) turnedAwayWhileHeld[0]++;   // "esgotado", mas há lugares presos por quem desistiu
                return;
            }
            int id = holdSeq[0]++;
            int s = seat;
            if (wasReleased[s]) resold[0]++;
            state[s] = 1;
            holdOf[s] = id;
            wheel.schedule((long) ((loop.now + holdMs) / 1000) + 1, s, id);
            if (rnd.nextDouble() < 0.30) {
                abandonedHold[id] = true;
                abandonedHeld[0]++;
                return;
            }
            double payAfter = 60_000 + rnd.nextDouble() * 300_000;
            loop.after(payAfter, () -> {
                if (state[s] == 1 && holdOf[s] == id) {
                    state[s] = 2;                                      // pagou dentro do prazo
                } else {
                    latePayments[0]++;                                 // o hold já venceu
                    if (state[s] == 0) state[s] = 2;                   // o lugar ainda está livre: dá para confirmar
                    else { lateRefunds[0]++; return; }                 // outro já pegou: estorno
                }
                soldCount[0]++;
            });
        };
        for (int i = 0; i < 150_000; i++) loop.at(rnd.nextDouble() * 120_000, buy);
        for (double t = 120_000; t < 42 * 60_000; t += 50) loop.at(t, buy);
        loop.run();
        return new Result(holdMin, soldAt[10], soldAt[20], soldAt[42], turnedAwayWhileHeld[0], latePayments[0],
                lateRefunds[0], resold[0]);
    }
}
