package systemdesign.casestudies.urlshortener;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Quatro jeitos de gerar o código curto. Todos produzem um código único; mudam em quem precisa
 * conversar com quem, no que é previsível e no que acontece quando algo dá errado.
 */
public final class CodeGenerators {

    private CodeGenerators() {
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Hash da URL truncado: MD5(url) → 64 bits → mod 62^len → base62.
     *
     * A mesma URL sempre dá o mesmo código (deduplicação grátis, e não precisa de contador
     * central). Mas truncar cria COLISÕES: duas URLs diferentes com o mesmo código. Pelo
     * paradoxo do aniversário, com n URLs num espaço de N códigos há ~n²/(2N) colisões.
     * Quem gera precisa conferir no banco e, se colidiu, tentar de novo com um sal.
     */
    public static String hashCode(String url, int len, int attempt) {
        byte[] d = md5(attempt == 0 ? url : url + "#" + attempt);
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (d[i] & 0xff);
        return Base62.encode(Long.remainderUnsigned(v, Base62.space(len)), len);
    }

    private static byte[] md5(String s) {
        try {
            return MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Contador embaralhado: o id sequencial passa por uma bijeção id → (A·id + B) mod 62⁷.
     * Como A não tem fator comum com 62⁷, cada id vira um código diferente (zero colisões), e
     * ids vizinhos viram códigos que não parecem vizinhos. NÃO é criptografia: quem descobrir A e B
     * desfaz. Serve para não entregar "quantos links existem" e para dificultar varrer códigos.
     */
    public static final class Scrambler {
        static final long M = Base62.space(7);
        static final long A = 2_147_483_647L;      // primo, não divide 62⁷ = 2⁷·31⁷
        static final long B = 1_234_567_891L;
        private static final long A_INV = BigInteger.valueOf(A).modInverse(BigInteger.valueOf(M)).longValueExact();

        public static String encode(long id) {
            long x = BigInteger.valueOf(A).multiply(BigInteger.valueOf(id)).add(BigInteger.valueOf(B)).mod(BigInteger.valueOf(M)).longValueExact();
            return Base62.encode(x, 7);
        }

        public static long decode(String code) {
            long x = Base62.decode(code);
            return BigInteger.valueOf(x - B).multiply(BigInteger.valueOf(A_INV)).mod(BigInteger.valueOf(M)).longValueExact();
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Snowflake (Twitter, 2010): 64 bits = 41 de timestamp em ms (desde uma época própria) +
     * 10 de máquina (até 1.024) + 12 de sequência (4.096 por ms por máquina).
     *
     * Cada máquina gera sozinha, sem conversar com ninguém, e os ids saem ordenados por tempo.
     * O ponto fraco é o relógio: se ele voltar (ajuste de NTP), a máquina poderia repetir um id.
     * Aqui ela espera o relógio alcançar o último instante usado (outras implementações recusam).
     */
    public static final class Snowflake {
        static final long EPOCH_MS = 1_767_225_600_000L;   // 2026-01-01T00:00:00Z
        private final long machine;
        private final LongSupplier clockMs;
        private long lastMs = -1;
        private long lastReading = -1;
        private long sequence;
        long idsWhileClockBehind, sequenceOverflows;

        public Snowflake(int machine, LongSupplier clockMs) {
            if (machine < 0 || machine >= 1024) throw new IllegalArgumentException("máquina deve estar em 0..1023");
            this.machine = machine;
            this.clockMs = clockMs;
        }

        public synchronized long next() {
            long now = clockMs.getAsLong();
            if (now < lastReading) idsWhileClockBehind++;   // o relógio VOLTOU: este id usa o último instante, não o relógio
            lastReading = Math.max(lastReading, now);
            if (now < lastMs) now = lastMs;           // nunca usa um instante anterior ao último id: espera alcançar
            if (now == lastMs) {
                sequence = (sequence + 1) & 0xFFF;
                if (sequence == 0) {                  // 4.096 ids neste ms: vai para o próximo
                    sequenceOverflows++;
                    now = lastMs + 1;
                }
            } else {
                sequence = 0;
            }
            lastMs = now;
            return ((now - EPOCH_MS) << 22) | (machine << 12) | sequence;
        }

        static long timestampOf(long id) {
            return (id >>> 22) + EPOCH_MS;
        }

        static long machineOf(long id) {
            return (id >>> 12) & 0x3FF;
        }

        static long sequenceOf(long id) {
            return id & 0xFFF;
        }
    }

    // ---------------------------------------------------------------------------------------

    /**
     * Blocos pré-alocados: um contador central (uma linha no banco, um INCR no Redis, um nó do
     * ZooKeeper) entrega FAIXAS de ids, e cada servidor gera localmente dentro da sua faixa.
     * O contador central é consultado uma vez a cada {@code blockSize} links. Um servidor que cai
     * perde o resto da faixa: sobram buracos na numeração, o que não tem problema nenhum.
     */
    public static final class BlockAllocator {
        private final AtomicLong central = new AtomicLong(1);
        private final long blockSize;
        long centralCalls;

        public BlockAllocator(long blockSize) {
            this.blockSize = blockSize;
        }

        /** Uma ida ao contador central: devolve o começo de uma faixa nova. */
        synchronized long takeBlock() {
            centralCalls++;
            return central.getAndAdd(blockSize);
        }

        public Server server() {
            return new Server();
        }

        public final class Server {
            private long next, end;
            boolean crashed;

            public long nextId() {
                if (next >= end) {
                    next = takeBlock();
                    end = next + blockSize;
                }
                return next++;
            }

            /** Cai: o resto da faixa nunca será usado. */
            long crash() {
                long lost = end - next;
                next = end = 0;
                crashed = true;
                return lost;
            }
        }
    }
}
