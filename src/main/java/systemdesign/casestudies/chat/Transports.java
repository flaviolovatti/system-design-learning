package systemdesign.casestudies.chat;

import java.util.Random;

/**
 * Como o servidor avisa o celular que chegou mensagem: polling, long polling ou conexão persistente.
 *
 * Simula {@code users} usuários durante {@code hours} horas; cada um recebe mensagens ao acaso
 * (processo de Poisson, {@code msgsPerHour} por hora). Mede quantas requisições ou frames cada
 * técnica gasta, quantas voltaram vazias e quanto a mensagem esperou até chegar.
 *
 * Os bytes usam tamanhos típicos, não medidos: ~700 bytes de cabeçalhos HTTP por requisição + resposta,
 * e 2 a 6 bytes de cabeçalho por frame WebSocket (aqui, 6) mais um ping a cada 30 s.
 */
final class Transports {

    static final int HTTP_OVERHEAD = 700, WS_FRAME = 6, MSG_BYTES = 200;
    static final double RTT_MS = 100;

    record Result(String name, double requestsPerUserHour, double emptyPct, double avgDelayMs, double kbPerUserHour) {
    }

    private Transports() {
    }

    static Result polling(int users, double hours, double msgsPerHour, double intervalS, long seed) {
        Random rnd = new Random(seed);
        double horizon = hours * 3600_000, interval = intervalS * 1000;
        long requests = 0, empty = 0, msgs = 0;
        double delaySum = 0;
        for (int u = 0; u < users; u++) {
            double phase = rnd.nextDouble() * interval;
            double nextMsg = exp(rnd, msgsPerHour);
            for (double t = phase; t < horizon; t += interval) {
                requests++;
                int got = 0;
                while (nextMsg <= t) {
                    delaySum += t - nextMsg + RTT_MS / 2;
                    got++;
                    nextMsg += exp(rnd, msgsPerHour);
                }
                msgs += got;
                if (got == 0) empty++;
            }
        }
        double bytes = requests * HTTP_OVERHEAD + msgs * MSG_BYTES;
        return new Result("polling a cada " + (int) intervalS + " s", (double) requests / users / hours, 100.0 * empty / requests, delaySum / msgs, bytes / 1024 / users / hours);
    }

    /** O servidor segura a requisição até ter mensagem ou dar timeout; o cliente reabre na hora. */
    static Result longPolling(int users, double hours, double msgsPerHour, double timeoutS, long seed) {
        Random rnd = new Random(seed);
        double horizon = hours * 3600_000, timeout = timeoutS * 1000;
        long requests = 0, empty = 0, msgs = 0;
        double delaySum = 0;
        for (int u = 0; u < users; u++) {
            double open = rnd.nextDouble() * 1000;                // quando a requisição atual começou
            double nextMsg = exp(rnd, msgsPerHour);
            while (open < horizon) {
                requests++;
                if (nextMsg <= open + timeout) {
                    double respond = Math.max(nextMsg, open);    // mensagem pode ter chegado no "buraco" entre requisições
                    int got = 0;
                    while (nextMsg <= respond) {
                        delaySum += respond - nextMsg + RTT_MS / 2;
                        got++;
                        nextMsg += exp(rnd, msgsPerHour);
                    }
                    msgs += got;
                    open = respond + RTT_MS;                    // cliente recebe e reabre
                } else {
                    empty++;
                    open += timeout + RTT_MS;
                }
            }
        }
        double bytes = requests * HTTP_OVERHEAD + msgs * MSG_BYTES;
        return new Result("long polling (timeout " + (int) timeoutS + " s)", (double) requests / users / hours, 100.0 * empty / requests, delaySum / msgs, bytes / 1024 / users / hours);
    }

    /** Conexão aberta: o servidor empurra cada mensagem; um ping a cada 30 s mantém a conexão viva. */
    static Result webSocket(int users, double hours, double msgsPerHour, long seed) {
        Random rnd = new Random(seed);
        double horizon = hours * 3600_000;
        long msgs = 0;
        for (int u = 0; u < users; u++) {
            for (double t = exp(rnd, msgsPerHour); t < horizon; t += exp(rnd, msgsPerHour)) msgs++;
        }
        double pings = users * hours * 120;
        double frames = msgs + pings;
        double bytes = msgs * (MSG_BYTES + WS_FRAME) + pings * WS_FRAME * 2;
        return new Result("WebSocket (ping a cada 30 s)", frames / users / hours, 100.0 * pings / frames, RTT_MS / 2, bytes / 1024 / users / hours);
    }

    private static double exp(Random rnd, double perHour) {
        return -Math.log(1 - rnd.nextDouble()) * 3600_000 / perHour;
    }
}
