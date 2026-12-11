package systemdesign.storage.objectstorage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * O serviço de metadados: para cada "bucket/chave", a lista de versões, e cada versão aponta para
 * os chunks que formam o objeto.
 *
 * É aqui que mora a atomicidade: os chunks são gravados antes, e o objeto só passa a existir quando
 * esta tabela é atualizada, numa única operação. Um leitor vê a versão antiga inteira ou a nova
 * inteira, nunca um objeto pela metade.
 *
 * A tabela é ordenada pela chave (para o LIST em ordem lexicográfica) e particionada entre nós,
 * por hash ou por faixa de chaves (exemplo 29). A demo conta quantas partições cada escrita e cada
 * LIST toca.
 */
final class MetadataService {

    record Version(String versionId, List<String> chunks, long size, String etag, boolean deleteMarker, long at) {
    }

    enum Partitioning { HASH, RANGE }

    /** Página de um LIST, no formato do S3: chaves, "pastas" (common prefixes) e o token para continuar. */
    record ListPage(List<String> keys, List<String> commonPrefixes, String nextToken, int keysExamined, int partitionsTouched) {
    }

    private final TreeMap<String, List<Version>> objects = new TreeMap<>();
    private final Partitioning partitioning;
    private String[] boundaries;            // RANGE: limites superiores (exclusivos) das partições 0..P-2
    private final int partitions;
    final long[] writesPerPartition;

    MetadataService(Partitioning partitioning, int partitions) {
        this.partitioning = partitioning;
        this.partitions = partitions;
        this.writesPerPartition = new long[partitions];
        this.boundaries = new String[0];
    }

    /** Para RANGE: define os limites das faixas (P-1 chaves em ordem). */
    void setBoundaries(String[] b) {
        this.boundaries = b.clone();
        Arrays.sort(this.boundaries);
    }

    int partitionOf(String fullKey) {
        if (partitioning == Partitioning.HASH) return Math.floorMod(fmix(fullKey.hashCode()), partitions);
        int idx = Arrays.binarySearch(boundaries, fullKey);
        return idx >= 0 ? idx + 1 : -idx - 1;
    }

    /**
     * Grava a versão nova. Em bucket versionado, a anterior continua guardada; sem versionamento,
     * ela é substituída e devolvida (os chunks dela viram lixo).
     */
    Version commit(String fullKey, Version v, boolean versioned) {
        writesPerPartition[partitionOf(fullKey)]++;
        List<Version> vs = objects.computeIfAbsent(fullKey, k -> new ArrayList<>());
        Version replaced = null;
        if (!versioned && !vs.isEmpty()) {
            replaced = vs.remove(vs.size() - 1);
        }
        vs.add(v);
        return replaced;
    }

    /** Remove a chave de vez (bucket sem versionamento). Devolve a versão removida. */
    Version remove(String fullKey) {
        writesPerPartition[partitionOf(fullKey)]++;
        List<Version> vs = objects.remove(fullKey);
        return vs == null || vs.isEmpty() ? null : vs.get(vs.size() - 1);
    }

    Version latest(String fullKey) {
        List<Version> vs = objects.get(fullKey);
        return vs == null || vs.isEmpty() ? null : vs.get(vs.size() - 1);
    }

    Version get(String fullKey, String versionId) {
        List<Version> vs = objects.get(fullKey);
        if (vs == null) return null;
        for (Version v : vs) if (v.versionId().equals(versionId)) return v;
        return null;
    }

    List<Version> versions(String fullKey) {
        return objects.getOrDefault(fullKey, List.of());
    }

    /** Apaga versões antigas além das {@code keep} mais recentes (regra de lifecycle). Devolve as apagadas. */
    List<Version> expireNoncurrent(String fullKey, int keep) {
        List<Version> vs = objects.get(fullKey);
        List<Version> gone = new ArrayList<>();
        while (vs != null && vs.size() > keep + 1) gone.add(vs.remove(0));
        return gone;
    }

    /** Todos os chunks referenciados por alguma versão (a fase "mark" do mark-and-sweep). */
    Set<String> referencedChunks() {
        Set<String> live = new HashSet<>();
        for (List<Version> vs : objects.values()) for (Version v : vs) live.addAll(v.chunks());
        return live;
    }

    /**
     * LIST bucket/prefixo, com delimitador opcional e paginação.
     * Com delimitador "/", tudo o que tem outra "/" depois do prefixo vira um único common prefix:
     * é assim que aparecem "pastas", que não existem de verdade (só há chaves com barras no nome).
     */
    ListPage list(String bucket, String prefix, String delimiter, String startAfter, int maxKeys) {
        String base = bucket + "/";
        String from = base + prefix;
        if (startAfter != null && (base + startAfter).compareTo(from) > 0) from = base + startAfter + "\u0000";
        List<String> keys = new ArrayList<>();
        List<String> prefixes = new ArrayList<>();
        int examined = 0;
        String last = null;
        String cursor = from;
        while (keys.size() + prefixes.size() < maxKeys) {
            Map.Entry<String, List<Version>> e = objects.ceilingEntry(cursor);
            if (e == null || !e.getKey().startsWith(base + prefix)) {
                last = null;
                break;
            }
            examined++;
            String key = e.getKey().substring(base.length());
            String rest = key.substring(prefix.length());
            int idx = delimiter == null ? -1 : rest.indexOf(delimiter);
            if (idx >= 0) {
                String cp = prefix + rest.substring(0, idx + delimiter.length());
                prefixes.add(cp);
                last = cp;
                cursor = base + cp + "￿";           // pula todas as chaves dessa "pasta" de uma vez
            } else {
                Version v = e.getValue().get(e.getValue().size() - 1);
                if (!v.deleteMarker()) keys.add(key);
                last = key;
                cursor = e.getKey() + "\u0000";
            }
        }
        // há mais? só se existir alguma chave depois do cursor ainda com o prefixo
        Map.Entry<String, List<Version>> more = objects.ceilingEntry(cursor);
        String next = (last != null && more != null && more.getKey().startsWith(base + prefix)) ? last : null;
        int touched = partitionsTouched(base + prefix);
        return new ListPage(keys, prefixes, next, examined, touched);
    }

    /** Quantas partições um LIST por prefixo precisa consultar. */
    int partitionsTouched(String fullPrefix) {
        if (partitioning == Partitioning.HASH) return partitions;   // o prefixo está espalhado por todas
        int lo = partitionOf(fullPrefix);
        int hi = partitionOf(fullPrefix + "￿");
        return hi - lo + 1;
    }

    int keyCount() {
        return objects.size();
    }

    /** Chaves vivas numa faixa [lo, hi) (para dividir partições quentes na demo). */
    List<String> keysBetween(String lo, String hi) {
        return new ArrayList<>((hi == null ? objects.tailMap(lo, true) : objects.subMap(lo, true, hi, false)).keySet());
    }

    private static int fmix(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }
}
