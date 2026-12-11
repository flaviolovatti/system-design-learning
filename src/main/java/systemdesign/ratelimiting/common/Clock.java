package systemdesign.ratelimiting.common;

/**
 * Abstração do relógio.
 *
 * Por que não chamar System.nanoTime() direto dentro do TokenBucket?
 *  1. Testabilidade: com um relógio falso (FakeClock) conseguimos "avançar o tempo"
 *     de forma determinística, sem Thread.sleep().
 *  2. Correção: usamos um relógio MONOTÔNICO (nanoTime), que nunca volta para trás.
 *     System.currentTimeMillis() pode pular (ajuste de NTP, horário de verão) e
 *     isso geraria tokens "do nada" ou travaria o refill.
 */
@FunctionalInterface
public interface Clock {

    long nanoTime();

    static Clock system() {
        return System::nanoTime;
    }
}
