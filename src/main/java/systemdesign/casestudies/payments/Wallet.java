package systemdesign.casestudies.payments;

import java.util.Random;

/**
 * Dois saques concorrentes na mesma carteira, com intercalação determinística:
 *   A lê o saldo · B lê o saldo · A confere e grava · B confere e grava
 *
 * É o lost update do exemplo 21, agora com dinheiro de verdade.
 */
final class Wallet {

    enum Mode {
        /** Lê o saldo, confere, grava saldo − valor. A segunda gravação apaga a primeira. */
        READ_MODIFY_WRITE,
        /** Saldo derivado do livro, mas a conferência usa a leitura antiga: os dois lançamentos entram. */
        LEDGER_WITHOUT_LOCK,
        /** SELECT ... FOR UPDATE: o segundo espera o primeiro terminar e confere de novo. */
        ROW_LOCK,
        /** Versão na linha: grava só se a versão não mudou; se mudou, relê e confere de novo. */
        VERSION_CHECK
    }

    record Stats(int rounds, int bothPaid, long paidOutCents, long debitedCents, int overdrafts, int retries) {
        long createdFromNothing() {
            return paidOutCents - debitedCents;
        }
    }

    static Stats run(Mode mode, int rounds, long seed) {
        Random rnd = new Random(seed);
        int bothPaid = 0, overdrafts = 0, retries = 0;
        long paidOut = 0, debited = 0;
        for (int i = 0; i < rounds; i++) {
            long balance = 5_000 + rnd.nextInt(10_001);           // R$ 50 a R$ 150
            long a = 3_000 + rnd.nextInt(7_001), b = 3_000 + rnd.nextInt(7_001);
            long start = balance;
            boolean payA, payB;
            switch (mode) {
                case READ_MODIFY_WRITE -> {
                    long readA = balance, readB = balance;
                    payA = readA >= a;
                    if (payA) balance = readA - a;
                    payB = readB >= b;
                    if (payB) balance = readB - b;                // sobrescreve a gravação de A
                }
                case LEDGER_WITHOUT_LOCK -> {
                    long readA = balance, readB = balance;
                    payA = readA >= a;
                    payB = readB >= b;
                    if (payA) balance -= a;                       // os dois lançamentos entram no livro
                    if (payB) balance -= b;
                }
                case ROW_LOCK -> {
                    payA = balance >= a;
                    if (payA) balance -= a;
                    payB = balance >= b;                          // B esperou o lock e leu o saldo novo
                    if (payB) balance -= b;
                }
                default -> {                                      // VERSION_CHECK
                    long readA = balance, readB = balance;
                    int version = 0, verA = version, verB = version;
                    payA = readA >= a;
                    if (payA && verA == version) { balance = readA - a; version++; }
                    payB = readB >= b;
                    if (payB && verB != version) {                // conflito: relê e confere de novo
                        retries++;
                        payB = balance >= b;
                    }
                    if (payB) { balance -= b; version++; }
                }
            }
            if (payA && payB) bothPaid++;
            if (payA) paidOut += a;
            if (payB) paidOut += b;
            debited += start - balance;
            if (balance < 0) overdrafts++;
        }
        return new Stats(rounds, bothPaid, paidOut, debited, overdrafts, retries);
    }
}
