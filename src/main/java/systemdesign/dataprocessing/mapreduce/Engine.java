package systemdesign.dataprocessing.mapreduce;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.function.Function;

/**
 * As três fases de verdade, sobre os dados de verdade (o tempo é simulado em {@link Cluster}).
 *
 *   MAP:     cada split vira pares (chave, valor), sem olhar os outros splits.
 *   SHUFFLE: cada par vai para o reducer hash(chave) mod R; cada reducer ordena o que recebeu,
 *            para que todos os valores de uma chave fiquem juntos.
 *   REDUCE:  para cada chave, junta todos os valores dela.
 *
 * O combiner é um "reduce local" rodado no fim do map: se a operação é associativa (soma, máximo),
 * cada map manda uma linha por chave em vez de uma por registro, e o shuffle encolhe.
 */
final class Engine {

    record Pair(String key, String value) {
        long bytes() {
            return key.length() + value.length() + 2;
        }
    }

    /** Saída de um map: um balde por reducer, com o tamanho em registros e bytes. */
    record MapOutput(int splitId, List<List<Pair>> buckets, long records, long bytes) {
    }

    /** Resultado do job: a saída final e o que cada reducer recebeu. */
    record JobData(Map<String, String> output, long[] reducerRecords, long[] reducerBytes, List<MapOutput> maps, long shuffleRecords, long shuffleBytes) {
    }

    private Engine() {
    }

    static int partition(String key, int reducers) {
        return Math.floorMod(key.hashCode(), reducers);
    }

    static MapOutput map(LogData.Split split, Function<String, List<Pair>> mapper, BinaryOperator<String> combiner, int reducers) {
        List<List<Pair>> buckets = new ArrayList<>();
        for (int r = 0; r < reducers; r++) buckets.add(new ArrayList<>());
        if (combiner == null) {
            for (String line : split.lines()) for (Pair p : mapper.apply(line)) buckets.get(partition(p.key(), reducers)).add(p);
        } else {
            Map<String, String> local = new HashMap<>();
            for (String line : split.lines()) for (Pair p : mapper.apply(line)) local.merge(p.key(), p.value(), combiner);
            local.forEach((k, v) -> buckets.get(partition(k, reducers)).add(new Pair(k, v)));
        }
        long rec = 0, bytes = 0;
        for (List<Pair> b : buckets) {
            rec += b.size();
            for (Pair p : b) bytes += p.bytes();
        }
        return new MapOutput(split.id(), buckets, rec, bytes);
    }

    /** Shuffle + reduce: o reducer r recebe o balde r de todos os maps, ordena por chave e reduz. */
    static JobData run(List<LogData.Split> splits, Function<String, List<Pair>> mapper, BinaryOperator<String> combiner,
                       Function<List<String>, String> reducer, int reducers) {
        List<MapOutput> maps = new ArrayList<>();
        for (LogData.Split s : splits) maps.add(map(s, mapper, combiner, reducers));
        long[] recs = new long[reducers], bytes = new long[reducers];
        Map<String, String> output = new TreeMap<>();
        long shRec = 0, shBytes = 0;
        for (int r = 0; r < reducers; r++) {
            TreeMap<String, List<String>> grouped = new TreeMap<>();   // "ordenar e agrupar" do shuffle
            for (MapOutput m : maps) {
                for (Pair p : m.buckets().get(r)) {
                    grouped.computeIfAbsent(p.key(), k -> new ArrayList<>()).add(p.value());
                    recs[r]++;
                    bytes[r] += p.bytes();
                }
            }
            for (Map.Entry<String, List<String>> e : grouped.entrySet()) output.put(e.getKey(), reducer.apply(e.getValue()));
            shRec += recs[r];
            shBytes += bytes[r];
        }
        return new JobData(output, recs, bytes, maps, shRec, shBytes);
    }

    // ---------- jobs usados na demo ----------

    static List<Pair> visitsMapper(String line) {
        return List.of(new Pair(LogData.page(line), "1"));
    }

    static String sum(String a, String b) {
        return String.valueOf(Long.parseLong(a) + Long.parseLong(b));
    }

    static String sumAll(List<String> vs) {
        long s = 0;
        for (String v : vs) s += Long.parseLong(v);
        return String.valueOf(s);
    }

    static List<Pair> pageUserMapper(String line) {
        return List.of(new Pair(LogData.page(line), LogData.user(line)));
    }

    static String countDistinct(List<String> vs) {
        return String.valueOf(new java.util.HashSet<>(vs).size());
    }
}
