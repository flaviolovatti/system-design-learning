package systemdesign.partitioning.consistenthashing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Função de hash que posiciona chaves e nós num anel de 0 a 2^32 − 1.
 *
 * Requisitos para consistent hashing:
 *  - ESTÁVEL: o mesmo texto dá o mesmo hash em qualquer máquina, processo ou versão.
 *    Todos os clientes precisam concordar sobre onde cada chave mora.
 *  - BEM DISTRIBUÍDA: chaves parecidas ("user:1", "user:2") caem em pontos distantes.
 *    String.hashCode() falha aqui: valores próximos para strings próximas.
 *  - NÃO precisa ser criptográfica. MD5 é usado aqui por estar na JDK e por ser o que o
 *    ketama (memcached) usa; em produção, Murmur3 ou xxHash são mais rápidos.
 */
@FunctionalInterface
public interface HashFunction {

    long RING_SIZE = 1L << 32;

    /** Retorna um valor em [0, 2^32). */
    long hash(String value);

    static HashFunction md5() {
        ThreadLocal<MessageDigest> digest = ThreadLocal.withInitial(() -> {
            try {
                return MessageDigest.getInstance("MD5");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        });
        return value -> {
            byte[] d = digest.get().digest(value.getBytes(StandardCharsets.UTF_8));
            // primeiros 4 bytes como inteiro sem sinal de 32 bits
            return ((long) (d[0] & 0xFF) << 24) | ((d[1] & 0xFF) << 16) | ((d[2] & 0xFF) << 8) | (d[3] & 0xFF);
        };
    }
}
