package systemdesign.storage.objectstorage;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Um object store mínimo no estilo S3: PUT, GET, DELETE e LIST por bucket/chave.
 *
 * Desenho:
 *   cliente → API → (1) grava os chunks nos nós de dados  → (2) grava o metadado (ponto de commit)
 *
 * Opções que a demo liga e desliga:
 *  - versioned: sobrescrever e apagar guardam as versões antigas (apagar grava um delete marker);
 *  - contentAddressed: o id do chunk é o hash do conteúdo, e chunks iguais são guardados uma vez;
 *  - refcounting: cada chunk tem um contador de referências e é apagado quando chega a zero
 *    (a alternativa é o mark-and-sweep do {@link GarbageCollector}).
 *
 * Falhas injetáveis: o processo cai depois de gravar k chunks (antes do commit), ou entre o
 * commit e o decremento das referências da versão substituída.
 */
public class ObjectStore {

    /** O processo morreu no meio da operação. O que já foi gravado fica como está. */
    static final class Crash extends RuntimeException {
        Crash(String m) {
            super(m, null, false, false);
        }
    }

    /** Um GET achou um metadado apontando para um chunk que não existe mais: objeto corrompido. */
    static final class Corrupt extends RuntimeException {
        Corrupt(String m) {
            super(m, null, false, false);
        }
    }

    final ChunkStore chunks;
    final MetadataService meta;
    final int chunkSize;
    final boolean versioned;
    final boolean contentAddressed;
    final boolean refcounting;
    final Map<String, Integer> refs = new HashMap<>();
    long now;                                          // relógio lógico (para a carência do GC)
    private long versionSeq;
    private long uploadSeq;
    /** Uploads multipart em andamento: uploadId → (nº da parte → chunks e md5 da parte). Faz parte dos metadados. */
    final Map<String, Multipart> uploads = new HashMap<>();

    record Part(List<String> chunks, long size, byte[] md5) {
    }

    static final class Multipart {
        final String fullKey;
        final TreeMap<Integer, Part> parts = new TreeMap<>();

        Multipart(String fullKey) {
            this.fullKey = fullKey;
        }
    }

    ObjectStore(ChunkStore chunks, MetadataService meta, int chunkSize, boolean versioned, boolean contentAddressed, boolean refcounting) {
        this.chunks = chunks;
        this.meta = meta;
        this.chunkSize = chunkSize;
        this.versioned = versioned;
        this.contentAddressed = contentAddressed;
        this.refcounting = refcounting;
    }

    static ObjectStore simple(int chunkSize) {
        return new ObjectStore(new ChunkStore(true), new MetadataService(MetadataService.Partitioning.HASH, 8), chunkSize, false, false, false);
    }

    // ---------- PUT ----------

    public String put(String bucket, String key, byte[] data) {
        return put(bucket, key, data, -1, false);
    }

    /**
     * @param crashAfterChunks  -1: sem falha; k: o processo cai depois de gravar k chunks, antes do commit
     * @param crashBeforeDecrement  cai depois do commit e antes de soltar as referências da versão substituída
     */
    String put(String bucket, String key, byte[] data, int crashAfterChunks, boolean crashBeforeDecrement) {
        String full = bucket + "/" + key;
        List<String> ids = new ArrayList<>();
        for (int off = 0, i = 0; off < data.length || (data.length == 0 && i == 0); off += chunkSize, i++) {
            if (i == crashAfterChunks) throw new Crash("caiu depois de " + i + " chunks");
            int len = Math.min(chunkSize, data.length - off);
            ids.add(chunks.put(data, off, len, contentAddressed, now));
            if (data.length == 0) break;
        }
        if (crashAfterChunks >= ids.size()) throw new Crash("caiu antes do commit");
        return commit(full, ids, data.length, md5hex(data), crashBeforeDecrement);
    }

    private String commit(String full, List<String> ids, long size, String etag, boolean crashBeforeDecrement) {
        MetadataService.Version v = new MetadataService.Version("v" + (++versionSeq), List.copyOf(ids), size, etag, false, now);
        MetadataService.Version replaced = meta.commit(full, v, versioned);   // ← ponto de commit: o objeto passa a existir
        if (refcounting) {
            for (String id : ids) refs.merge(id, 1, Integer::sum);
            if (replaced != null) {
                if (crashBeforeDecrement) throw new Crash("caiu antes de soltar a versão antiga");
                release(replaced);
            }
        }
        return v.versionId();
    }

    private void release(MetadataService.Version v) {
        for (String id : v.chunks()) {
            int r = refs.merge(id, -1, Integer::sum);
            if (r <= 0) {
                refs.remove(id);
                chunks.delete(id);
            }
        }
    }

    // ---------- GET / DELETE ----------

    /** null = 404 (não existe, ou a versão atual é um delete marker). */
    public byte[] get(String bucket, String key) {
        return assemble(meta.latest(bucket + "/" + key));
    }

    public byte[] get(String bucket, String key, String versionId) {
        return assemble(meta.get(bucket + "/" + key, versionId));
    }

    private byte[] assemble(MetadataService.Version v) {
        if (v == null || v.deleteMarker()) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) v.size());
        for (String id : v.chunks()) {
            if (!chunks.contains(id)) throw new Corrupt("chunk " + id + " não existe");
            byte[] b = chunks.get(id);
            if (b != null) out.write(b, 0, b.length);
        }
        return out.toByteArray();
    }

    /** Bucket versionado: grava um delete marker (as versões antigas continuam). Sem versionamento: remove. */
    public void delete(String bucket, String key) {
        String full = bucket + "/" + key;
        if (versioned) {
            meta.commit(full, new MetadataService.Version("v" + (++versionSeq), List.of(), 0, "", true, now), true);
        } else {
            MetadataService.Version gone = meta.remove(full);
            if (refcounting && gone != null) release(gone);
        }
    }

    // ---------- multipart ----------

    String initiateMultipart(String bucket, String key) {
        String id = "up-" + (++uploadSeq);
        uploads.put(id, new Multipart(bucket + "/" + key));
        return id;
    }

    /** Grava uma parte. Reenviar a mesma parte substitui a anterior (os chunks antigos dela viram lixo). */
    void uploadPart(String uploadId, int partNumber, byte[] data) {
        Multipart m = uploads.get(uploadId);
        List<String> ids = new ArrayList<>();
        for (int off = 0; off < data.length; off += chunkSize) ids.add(chunks.put(data, off, Math.min(chunkSize, data.length - off), contentAddressed, now));
        m.parts.put(partNumber, new Part(ids, data.length, md5(data)));
    }

    /** Junta as partes num objeto só, atomicamente. ETag no formato do S3: md5 dos md5s das partes + "-N". */
    String completeMultipart(String uploadId) {
        Multipart m = uploads.remove(uploadId);
        List<String> ids = new ArrayList<>();
        long size = 0;
        ByteArrayOutputStream md5s = new ByteArrayOutputStream();
        for (Part p : m.parts.values()) {
            ids.addAll(p.chunks());
            size += p.size();
            md5s.writeBytes(p.md5());
        }
        String etag = HexFormat.of().formatHex(md5(md5s.toByteArray())) + "-" + m.parts.size();
        commit(m.fullKey, ids, size, etag, false);
        return etag;
    }

    void abortMultipart(String uploadId) {
        uploads.remove(uploadId);                         // as partes viram lixo, para o GC
    }

    // ---------- upload em streaming (um chunk por passo, para a demo do GC) ----------

    /** Um PUT em andamento: grava um chunk por {@link #step()} e faz o commit no fim. */
    final class StreamingPut {
        final String bucket, key;
        final byte[] data;
        final int length;
        final List<String> ids = new ArrayList<>();
        int off;
        boolean done;
        /** Para a demo: cair entre o commit e o decremento das referências da versão substituída. */
        boolean crashBeforeDecrement;

        StreamingPut(String bucket, String key, byte[] data, int length) {
            this.bucket = bucket;
            this.key = key;
            this.data = data;
            this.length = length;
        }

        /** Grava o próximo chunk; quando todos estiverem gravados, faz o commit. Devolve true quando terminou. */
        boolean step() {
            if (off < length) {
                int len = Math.min(chunkSize, length - off);
                ids.add(chunks.put(data, off, len, contentAddressed, now));
                off += len;
                return false;
            }
            done = true;
            String etag = length == data.length ? md5hex(data) : "";
            commit(bucket + "/" + key, ids, length, etag, crashBeforeDecrement);
            return true;
        }
    }

    StreamingPut startPut(String bucket, String key, byte[] data) {
        return new StreamingPut(bucket, key, data, data.length);
    }

    /** Upload dos primeiros {@code length} bytes de um buffer compartilhado (a demo do GC só conta chunks). */
    StreamingPut startPut(String bucket, String key, byte[] buffer, int length) {
        return new StreamingPut(bucket, key, buffer, length);
    }

    // ---------- util ----------

    static byte[] md5(byte[] data) {
        try {
            return MessageDigest.getInstance("MD5").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String md5hex(byte[] data) {
        return HexFormat.of().formatHex(md5(data));
    }
}
