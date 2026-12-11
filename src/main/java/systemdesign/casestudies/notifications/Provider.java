package systemdesign.casestudies.notifications;

import java.util.Random;
import java.util.Set;

/**
 * Provedor externo simulado (APNs, FCM, um serviço de e-mail ou de SMS).
 *
 * Três coisas que todo provedor real faz e que o sistema de notificações precisa respeitar:
 *  - limite de taxa: acima de {@code ratePerSec} (com rajada de 1 s), responde 429 "devagar";
 *  - falhas transitórias: uma fração das chamadas falha (5xx, timeout) e pode dar certo depois;
 *  - falhas permanentes: token de dispositivo que não existe mais (app desinstalado) nunca vai dar certo.
 *
 * As taxas são premissas da simulação, não números de nenhum provedor específico.
 */
final class Provider {

    enum Result { OK, RATE_LIMITED, TRANSIENT, INVALID_TOKEN }

    private final double ratePerSec;
    private final double transientFailure;
    private final Set<Integer> invalidTokens;
    private final Random rnd;
    private double tokens;
    private double lastMs;
    long calls, ok, rateLimited, transientErrors, invalid;

    Provider(double ratePerSec, double transientFailure, Set<Integer> invalidTokens, long seed) {
        this.ratePerSec = ratePerSec;
        this.transientFailure = transientFailure;
        this.invalidTokens = invalidTokens;
        this.rnd = new Random(seed);
        this.tokens = ratePerSec;
    }

    /** Uma chamada no instante {@code nowMs} para o dispositivo {@code token}. */
    Result send(double nowMs, int token) {
        calls++;
        tokens = Math.min(ratePerSec, tokens + (nowMs - lastMs) / 1000.0 * ratePerSec);
        lastMs = nowMs;
        if (tokens < 1) {
            rateLimited++;
            return Result.RATE_LIMITED;
        }
        tokens -= 1;
        if (invalidTokens.contains(token)) {
            invalid++;
            return Result.INVALID_TOKEN;
        }
        if (rnd.nextDouble() < transientFailure) {
            transientErrors++;
            return Result.TRANSIENT;
        }
        ok++;
        return Result.OK;
    }
}
