package systemdesign.casestudies.ticketing;

import systemdesign.ratelimiting.common.FakeClock;
import systemdesign.ratelimiting.tokenbucket.TokenBucketRateLimiter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Sala de espera (fila virtual) e robôs, em passos de 100 ms.
 *
 * O backend de compra aguenta 1.000 requisições por segundo, e uma compra precisa de 4 (mapa, reserva, pagamento,
 * confirmação): no máximo 250 compras por segundo. Na abertura, 300 mil pessoas estão com a página aberta.
 *
 *  - SEM FILA: todo mundo manda requisições; o que passa da capacidade recebe 503 e a pessoa tenta de novo em 2 a 4 s.
 *    A reserva (passo 2) vale 60 s: se a pessoa não termina a tempo, perde o lugar e volta ao passo 2.
 *  - COM FILA: a sala de espera deixa entrar 250 pessoas por segundo; quem entrou faz os 4 passos sem competir.
 *    Quem está na fila só consulta a própria posição, num serviço separado e barato.
 */
final class WaitingRoom {

    record Result(String label, int[] purchasesAtMin, double peakOfferedPerS, double soldOutS, int abandoned,
                  long expiredHolds) {
    }

    static final int USERS = 300_000, PURCHASES = 25_000, CAPACITY_PER_STEP = 100, STEP_MS = 100;
    static final int HOLD_STEPS = 600, ABANDON_STEPS = 3_000;      // reserva de 60 s; desiste depois de 5 min

    private WaitingRoom() {
    }

    static Result withoutQueue(long seed) {
        Random rnd = new Random(seed);
        int horizon = 6_000;                                          // 10 minutos
        List<List<Integer>> due = new ArrayList<>();
        for (int i = 0; i <= horizon + 100; i++) due.add(new ArrayList<>());
        int[] stage = new int[USERS];                                 // passos já concluídos (0..4)
        int[] holdAt = new int[USERS];
        for (int u = 0; u < USERS; u++) due.get(rnd.nextInt(10)).add(u);   // todos chegam no primeiro segundo
        int purchases = 0, abandoned = 0;
        long expired = 0;
        double peakOffered = 0;
        int[] atMin = new int[11];
        java.util.Arrays.fill(atMin, -1);
        double soldOut = Double.NaN;
        long offeredThisSecond = 0;
        for (int step = 0; step <= horizon && purchases < PURCHASES; step++) {
            List<Integer> senders = due.get(step);
            offeredThisSecond += senders.size();
            if (step % 10 == 9) { peakOffered = Math.max(peakOffered, offeredThisSecond); offeredThisSecond = 0; }
            // escolhe ao acaso quem cabe na capacidade deste passo
            for (int i = 0; i < Math.min(CAPACITY_PER_STEP, senders.size()); i++) {
                int j = i + rnd.nextInt(senders.size() - i);
                Integer tmp = senders.get(i); senders.set(i, senders.get(j)); senders.set(j, tmp);
            }
            for (int i = 0; i < senders.size(); i++) {
                int u = senders.get(i);
                if (step >= ABANDON_STEPS) { abandoned++; continue; }     // cansou de ver erro
                if (stage[u] >= 2 && stage[u] < 4 && step - holdAt[u] > HOLD_STEPS) {
                    stage[u] = 1;                                     // a reserva venceu antes de pagar: volta ao passo 2
                    expired++;
                }
                if (i < CAPACITY_PER_STEP) {
                    stage[u]++;
                    if (stage[u] == 2) holdAt[u] = step;
                    if (stage[u] == 4) {
                        purchases++;
                        if (purchases == PURCHASES) soldOut = (step + 1) * STEP_MS / 1000.0;
                        continue;
                    }
                    schedule(due, step + 1, u, horizon);              // próximo passo no próximo instante
                } else {
                    schedule(due, step + 20 + rnd.nextInt(21), u, horizon);   // 503: tenta de novo em 2 a 4 s
                }
            }
            if ((step + 1) % 600 == 0) atMin[(step + 1) / 600] = purchases;
            senders.clear();
        }
        for (int m = 1; m <= 10; m++) if (atMin[m] < 0) atMin[m] = purchases;   // esgotou antes: fica o total
        return new Result("sem fila", atMin, peakOffered, soldOut, abandoned, expired);
    }

    static Result withQueue() {
        int admittedPerStep = CAPACITY_PER_STEP / 4;                  // 25 por passo = 250 por segundo
        int purchases = 0;
        int[] atMin = new int[11];
        double soldOut = Double.NaN;
        double peak = 0;
        for (int step = 0; purchases < PURCHASES; step++) {
            // em regime: 25 entram, 25 terminam o 4º passo; o backend recebe 4 × 25 = 100 requisições por passo
            if (step >= 3) purchases = Math.min(PURCHASES, purchases + admittedPerStep);
            peak = Math.max(peak, 10.0 * Math.min(step + 1, 4) * admittedPerStep);
            if (purchases == PURCHASES) soldOut = (step + 1) * STEP_MS / 1000.0;
            if ((step + 1) % 600 == 0 && (step + 1) / 600 <= 10) atMin[(step + 1) / 600] = purchases;
        }
        for (int m = 1; m <= 10; m++) if (atMin[m] == 0) atMin[m] = PURCHASES;
        return new Result("com sala de espera", atMin, peak, soldOut, 0, 0);
    }

    private static void schedule(List<List<Integer>> due, int step, int u, int horizon) {
        due.get(Math.min(step, horizon + 100)).add(u);
    }

    // ---------------------------------------------------------------------------------------

    record BotResult(String label, int ticketsToBots, int ticketsTotal, long botAttempts, long botDenied) {
    }

    /**
     * Robôs: 40 operadores com 50 contas cada (2.000 contas) tentando a cada 50 ms, contra 300 mil pessoas tentando
     * a cada 2 a 4 s. A cada passo, o servidor aceita 25 compras de 2 ingressos sorteadas entre as tentativas.
     */
    static BotResult bots(String label, int ticketsPerAccountCap, boolean rateLimit, int accountsPerOperator, long seed) {
        Random rnd = new Random(seed);
        int botAccounts = 40 * accountsPerOperator, tickets = 0, toBots = 0, total = 2 * PURCHASES;
        int[] botTickets = new int[botAccounts];
        boolean[] humanDone = new boolean[USERS];
        List<List<Integer>> due = new ArrayList<>();
        int horizon = 12_000;
        for (int i = 0; i <= horizon + 60; i++) due.add(new ArrayList<>());
        for (int u = 0; u < USERS; u++) due.get(rnd.nextInt(10)).add(u);
        FakeClock clock = new FakeClock();
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1.0 / 3, clock);   // 1 tentativa a cada 3 s, rajada de 2
        long botAttempts = 0, botDenied = 0;
        for (int step = 0; step <= horizon && tickets < total; step++) {
            if (step > 0) clock.advance(Duration.ofMillis(STEP_MS));
            List<Integer> attempts = new ArrayList<>();              // >= 0: pessoa; < 0: conta de robô (-1 - índice)
            for (int u : due.get(step)) if (!humanDone[u]) attempts.add(u);
            for (int b = 0; b < botAccounts; b++) {
                if (ticketsPerAccountCap > 0 && botTickets[b] >= ticketsPerAccountCap) continue;
                for (int k = 0; k < 2; k++) {                        // 20 tentativas por segundo
                    botAttempts++;
                    if (rateLimit && !limiter.tryAcquire("conta-" + b).allowed()) { botDenied++; continue; }
                    attempts.add(-1 - b);
                }
            }
            for (int i = 0; i < Math.min(25, attempts.size()) && tickets < total; i++) {
                int j = i + rnd.nextInt(attempts.size() - i);
                int who = attempts.get(j);
                attempts.set(j, attempts.get(i));
                attempts.set(i, who);
                if (who >= 0) {
                    if (humanDone[who]) continue;
                    humanDone[who] = true;
                } else {
                    int b = -1 - who;
                    if (ticketsPerAccountCap > 0 && botTickets[b] >= ticketsPerAccountCap) continue;
                    botTickets[b] += 2;
                    toBots += 2;
                }
                tickets += 2;
            }
            for (int i = Math.min(25, attempts.size()); i < attempts.size(); i++) {
                int who = attempts.get(i);
                if (who >= 0 && !humanDone[who]) due.get(Math.min(horizon + 60, step + 20 + rnd.nextInt(21))).add(who);
            }
            for (int i = 0; i < Math.min(25, attempts.size()); i++) {
                int who = attempts.get(i);                           // pessoa sorteada que não comprou (repetida): volta
                if (who >= 0 && !humanDone[who]) due.get(Math.min(horizon + 60, step + 20)).add(who);
            }
            due.get(step).clear();
        }
        return new BotResult(label, toBots, tickets, botAttempts, botDenied);
    }
}
