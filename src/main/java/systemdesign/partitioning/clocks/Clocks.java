package systemdesign.partitioning.clocks;

import java.util.Arrays;

/**
 * Os quatro relógios comparados neste exemplo.
 *
 *  - {@link Physical}: o relógio da máquina. Tem deslocamento (offset) em relação ao tempo real, deriva
 *    (drift, em ppm) e pode SALTAR PARA TRÁS quando o NTP corrige um relógio adiantado.
 *  - {@link Lamport}: um contador. Respeita a causalidade (se a → b, então L(a) &lt; L(b)), mas não diz
 *    nada sobre eventos concorrentes e não tem relação com a hora.
 *  - {@link Vector}: um contador por nó. Detecta concorrência exatamente, ao custo de O(N) por timestamp.
 *  - {@link Hlc}: Hybrid Logical Clock (Kulkarni et al., 2014). Parte física (ms) + contador lógico.
 *    Respeita a causalidade como o Lamport, fica perto da hora real e cabe em 64 bits.
 */
final class Clocks {

    private Clocks() {
    }

    // ---------------------------------------------------------------------------------------

    /** Relógio físico de um nó: leitura = tempo real + offset + drift, com saltos opcionais. */
    static final class Physical {
        final double offsetMs;
        final double driftPpm;
        private double jumpAtMs = Double.MAX_VALUE;
        private double jumpMs;

        Physical(double offsetMs, double driftPpm) {
            this.offsetMs = offsetMs;
            this.driftPpm = driftPpm;
        }

        /** O NTP corrige o relógio em {@code deltaMs} (negativo = volta no tempo) no instante real {@code atMs}. */
        Physical stepAt(double atMs, double deltaMs) {
            this.jumpAtMs = atMs;
            this.jumpMs = deltaMs;
            return this;
        }

        long read(double trueMs) {
            double t = trueMs + offsetMs + driftPpm * 1e-6 * trueMs;
            if (trueMs >= jumpAtMs) t += jumpMs;
            return (long) Math.floor(t);
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Relógio de Lamport: incrementa a cada evento; ao receber, pula para max(local, mensagem) + 1. */
    static final class Lamport {
        long value;

        long tick() {
            return ++value;
        }

        long receive(long msg) {
            value = Math.max(value, msg) + 1;
            return value;
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Vector clock: um contador por nó. */
    static final class Vector {
        final long[] v;
        final int self;

        Vector(int n, int self) {
            this.v = new long[n];
            this.self = self;
        }

        long[] tick() {
            v[self]++;
            return v.clone();
        }

        long[] receive(long[] msg) {
            for (int i = 0; i < v.length; i++) v[i] = Math.max(v[i], msg[i]);
            v[self]++;
            return v.clone();
        }

        /** a → b se a ≤ b em todas as posições e a ≠ b. */
        static boolean happenedBefore(long[] a, long[] b) {
            boolean strictly = false;
            for (int i = 0; i < a.length; i++) {
                if (a[i] > b[i]) return false;
                if (a[i] < b[i]) strictly = true;
            }
            return strictly;
        }

        static boolean concurrent(long[] a, long[] b) {
            return !happenedBefore(a, b) && !happenedBefore(b, a) && !Arrays.equals(a, b);
        }
    }

    // ---------------------------------------------------------------------------------------

    /** Um timestamp de HLC: parte física {@code l} (ms) e contador lógico {@code c}. */
    record HlcTs(long l, int c) implements Comparable<HlcTs> {
        public int compareTo(HlcTs o) {
            return l != o.l ? Long.compare(l, o.l) : Integer.compare(c, o.c);
        }

        /** 48 bits de milissegundos (até o ano 10889) + 16 bits de contador = um long. */
        long packed() {
            return (l << 16) | c;
        }

        @Override
        public String toString() {
            return l + "." + c;
        }
    }

    /**
     * Hybrid Logical Clock.
     *   evento local ou envio:  l' = max(l, pt);           c = (l' == l) ? c + 1 : 0
     *   recebimento de (lm, cm): l' = max(l, lm, pt);
     *        c = l' == l == lm ? max(c, cm) + 1 : l' == l ? c + 1 : l' == lm ? cm + 1 : 0
     * Garantias: se a → b então hlc(a) &lt; hlc(b); e l − pt nunca passa do maior deslocamento entre relógios.
     */
    static final class Hlc {
        long l;
        int c;
        int maxCounter;

        HlcTs now(long pt) {
            long old = l;
            l = Math.max(old, pt);
            c = l == old ? c + 1 : 0;
            maxCounter = Math.max(maxCounter, c);
            return new HlcTs(l, c);
        }

        HlcTs receive(HlcTs m, long pt) {
            long old = l;
            l = Math.max(Math.max(old, m.l()), pt);
            if (l == old && l == m.l()) c = Math.max(c, m.c()) + 1;
            else if (l == old) c = c + 1;
            else if (l == m.l()) c = m.c() + 1;
            else c = 0;
            maxCounter = Math.max(maxCounter, c);
            return new HlcTs(l, c);
        }
    }
}
