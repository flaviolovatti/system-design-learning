package systemdesign.casestudies.filesync;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Armazém de chunks endereçado pelo conteúdo: a chave é o SHA-256 do chunk.
 *
 * Dois chunks iguais (de versões diferentes do mesmo arquivo, ou de usuários diferentes) têm a mesma
 * chave e são guardados uma vez só. O cliente pergunta "quais destes hashes você já tem?" antes de
 * enviar, e só sobe os que faltam. No mundo real, isto mora num object storage (exemplo 58).
 */
final class ChunkStore {

    private final Map<String, Integer> chunks = new HashMap<>();   // hash → tamanho
    long logicalBytes;    // o que os clientes "guardaram" somando todas as versões
    long physicalBytes;   // o que ocupa de fato
    long uploadedBytes;   // o que passou pela rede

    static String sha256(byte[] data, int from, int to) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(data, from, to - from);
            return HexFormat.of().formatHex(md.digest()).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Hashes de cada chunk do arquivo. */
    static List<String> hashes(byte[] data, List<int[]> bounds) {
        List<String> out = new ArrayList<>(bounds.size());
        for (int[] b : bounds) out.add(sha256(data, b[0], b[1]));
        return out;
    }

    boolean has(String hash) {
        return chunks.containsKey(hash);
    }

    /** Sobe só os chunks que o servidor ainda não tem. Devolve os bytes enviados. */
    long put(byte[] data, List<int[]> bounds, List<String> hashes) {
        long sent = 0;
        for (int i = 0; i < bounds.size(); i++) {
            int size = bounds.get(i)[1] - bounds.get(i)[0];
            logicalBytes += size;
            if (!chunks.containsKey(hashes.get(i))) {
                chunks.put(hashes.get(i), size);
                physicalBytes += size;
                sent += size;
            }
        }
        uploadedBytes += sent;
        return sent;
    }

    int distinctChunks() {
        return chunks.size();
    }
}
