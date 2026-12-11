package systemdesign.observability.logs;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Duas formas de guardar e consultar logs.
 *
 * FullIndex (estilo Elasticsearch): cada palavra de cada campo vira um termo de um índice invertido
 * (exemplo 39), e o documento original fica guardado. Qualquer busca é rápida; o índice custa caro.
 * Premissas de tamanho (declaradas): 4 bytes por posting, termo + 8 bytes por entrada do dicionário,
 * documento guardado em JSON sem compressão.
 *
 * LabelStore (estilo Loki): só os rótulos (por padrão service e level) são indexados; as linhas de cada
 * combinação de rótulos (um "stream") vão em blocos de até 1.000 linhas comprimidos com Deflate.
 * Buscar por rótulo é barato; buscar dentro do texto exige descomprimir e varrer os blocos dos streams escolhidos.
 */
final class Storage {

    // ---------------------------------------------------------------- índice completo
    static final class FullIndex {
        final Map<String, List<Integer>> postings = new HashMap<>();
        final List<String> docs = new ArrayList<>();
        long rawBytes;

        void add(LogGen.Event e) {
            int id = docs.size();
            String j = e.json();
            docs.add(j);
            rawBytes += j.getBytes(StandardCharsets.UTF_8).length;
            term("service:" + e.service(), id); term("level:" + e.level(), id); term("trace_id:" + e.traceId(), id);
            for (String w : e.msg().toLowerCase().split("[^\\p{L}\\p{N}@._-]+")) if (!w.isEmpty()) term("msg:" + w, id);
        }

        private void term(String t, int id) {
            List<Integer> l = postings.computeIfAbsent(t, k -> new ArrayList<>());
            if (l.isEmpty() || l.get(l.size() - 1) != id) l.add(id);
        }

        long indexBytes() {
            long b = 0;
            for (Map.Entry<String, List<Integer>> e : postings.entrySet()) b += e.getKey().length() + 8 + 4L * e.getValue().size();
            return b;
        }

        /** AND de termos: interseção das listas, da menor para a maior. Devolve [resultados, postings lidos]. */
        long[] and(String... terms) {
            List<List<Integer>> ls = new ArrayList<>();
            for (String t : terms) ls.add(postings.getOrDefault(t, List.of()));
            ls.sort((a, b) -> a.size() - b.size());
            long read = 0;
            java.util.Set<Integer> cur = new java.util.HashSet<>(ls.get(0)); read += ls.get(0).size();
            for (int i = 1; i < ls.size(); i++) {
                java.util.Set<Integer> next = new java.util.HashSet<>();
                for (int id : ls.get(i)) { read++; if (cur.contains(id)) next.add(id); }
                cur = next;
            }
            return new long[]{cur.size(), read};
        }
    }

    // ---------------------------------------------------------------- rótulos + blocos comprimidos
    static final class LabelStore {
        static final int CHUNK = 1000;
        final Function<LogGen.Event, String> labels;
        final Map<String, List<byte[]>> chunks = new LinkedHashMap<>();
        final Map<String, StringBuilder> open = new LinkedHashMap<>();
        final Map<String, Integer> openCount = new HashMap<>();
        long rawBytes, compressedBytes;
        int chunkCount;

        LabelStore(Function<LogGen.Event, String> labels) {
            this.labels = labels;
        }

        void add(LogGen.Event e) {
            String k = labels.apply(e);
            String line = e.json();
            rawBytes += line.getBytes(StandardCharsets.UTF_8).length + 1;
            open.computeIfAbsent(k, x -> new StringBuilder()).append(line).append('\n');
            int c = openCount.merge(k, 1, Integer::sum);
            if (c >= CHUNK) flush(k);
        }

        void flushAll() {
            for (String k : new ArrayList<>(open.keySet())) flush(k);
        }

        private void flush(String k) {
            StringBuilder sb = open.remove(k);
            openCount.remove(k);
            if (sb == null || sb.length() == 0) return;
            byte[] z = deflate(sb.toString().getBytes(StandardCharsets.UTF_8));
            chunks.computeIfAbsent(k, x -> new ArrayList<>()).add(z);
            compressedBytes += z.length;
            chunkCount++;
        }

        int streams() {
            return chunks.size();
        }

        /** Índice dos rótulos: rótulo + 16 bytes por bloco (ponteiro e intervalo de tempo). */
        long indexBytes() {
            long b = 0;
            for (Map.Entry<String, List<byte[]>> e : chunks.entrySet()) b += e.getKey().length() + 16L * e.getValue().size();
            return b;
        }

        /** Escolhe os streams pelo filtro de rótulo, descomprime os blocos e procura o texto. [achadas, linhas varridas, bytes descomprimidos]. */
        long[] grep(java.util.function.Predicate<String> streamFilter, String needle) {
            long found = 0, scanned = 0, bytes = 0;
            for (Map.Entry<String, List<byte[]>> e : chunks.entrySet()) {
                if (!streamFilter.test(e.getKey())) continue;
                for (byte[] z : e.getValue()) {
                    String txt = inflate(z);
                    bytes += txt.length();
                    for (String l : txt.split("\n")) { scanned++; if (l.contains(needle)) found++; }
                }
            }
            return new long[]{found, scanned, bytes};
        }
    }

    static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(Deflater.BEST_SPEED);
        d.setInput(in); d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length / 4 + 64);
        byte[] buf = new byte[8192];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        return out.toByteArray();
    }

    static String inflate(byte[] z) {
        try {
            Inflater inf = new Inflater();
            inf.setInput(z);
            ByteArrayOutputStream out = new ByteArrayOutputStream(z.length * 5);
            byte[] buf = new byte[8192];
            while (!inf.finished()) { int n = inf.inflate(buf); if (n == 0 && inf.needsInput()) break; out.write(buf, 0, n); }
            inf.end();
            return out.toString(StandardCharsets.UTF_8);
        } catch (java.util.zip.DataFormatException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
