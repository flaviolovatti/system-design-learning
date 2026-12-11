package systemdesign.storage.objectstorage;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Os nós de dados: guardam CHUNKS imutáveis, cada um com um id.
 *
 * Um chunk nunca é editado. Sobrescrever um objeto grava chunks novos e troca o metadado; os
 * chunks antigos viram lixo até a coleta. Isso é o que permite a escrita atômica (o objeto só
 * aparece quando o metadado é gravado) e a replicação ou erasure coding de cada chunk como uma
 * unidade (exemplos 40 e 24).
 *
 * O id pode ser:
 *  - um contador (cada escrita é um chunk novo), ou
 *  - o hash SHA-256 do conteúdo (endereçamento por conteúdo): dois chunks iguais têm o mesmo id
 *    e são guardados uma vez só (deduplicação).
 *
 * Com {@code retainData = false} a demo guarda só o tamanho, para medir conjuntos grandes sem
 * ocupar a memória com os bytes.
 */
final class ChunkStore {

    record Stored(String id, byte[] data, int size, long writtenAt) {
    }

    private final Map<String, Stored> chunks = new HashMap<>();
    private final boolean retainData;
    private long seq;
    long bytesWritten;      // bytes realmente gravados nos nós de dados (a dedup não grava o repetido)
    long dedupHits;

    ChunkStore(boolean retainData) {
        this.retainData = retainData;
    }

    String put(byte[] data, int off, int len, boolean contentAddressed, long now) {
        String id;
        if (contentAddressed) {
            id = sha256(data, off, len);
            if (chunks.containsKey(id)) {
                dedupHits++;
                return id;                       // já existe: não grava de novo
            }
        } else {
            id = "c" + (++seq);
        }
        byte[] copy = retainData ? java.util.Arrays.copyOfRange(data, off, off + len) : null;
        chunks.put(id, new Stored(id, copy, len, now));
        bytesWritten += len;
        return id;
    }

    byte[] get(String id) {
        Stored s = chunks.get(id);
        return s == null ? null : s.data();
    }

    boolean contains(String id) {
        return chunks.containsKey(id);
    }

    void delete(String id) {
        chunks.remove(id);
    }

    long writtenAt(String id) {
        return chunks.get(id).writtenAt();
    }

    List<String> ids() {
        return new ArrayList<>(chunks.keySet());
    }

    int count() {
        return chunks.size();
    }

    long physicalBytes() {
        long b = 0;
        for (Stored s : chunks.values()) b += s.size();
        return b;
    }

    static String sha256(byte[] data, int off, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(data, off, len);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
