package systemdesign.observability.metrics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Um banco de séries temporais mínimo, com o desenho do TSDB do Prometheus:
 *
 *  - HEAD: as últimas 2 h ficam na memória, um chunk Gorilla por série. Toda amostra também vai para o WAL
 *    (append sequencial), para sobreviver a um crash — a mesma ideia da LSM tree do exemplo 18.
 *  - BLOCOS: a cada 2 h, o head vira um bloco imutável no disco (chunks + índice de labels), e o WAL daquele
 *    trecho pode ser apagado. Blocos são imutáveis: retenção é apagar blocos inteiros; compactação junta blocos
 *    vizinhos em blocos maiores.
 *  - CONSULTA: só abre os blocos cujo intervalo de tempo cruza o pedido.
 */
public final class Tsdb {

    public record Block(long minT, long maxT, int series, long samples, long bytes) {
    }

    static final long BLOCK_MS = 2 * 3600_000L;

    private final Map<String, Gorilla.Chunk> head = new TreeMap<>();
    private final List<long[]> wal = new ArrayList<>();          // {ts, id da série} (o valor fica implícito na contagem)
    private final Map<String, Integer> seriesIds = new HashMap<>();
    final List<Block> blocks = new ArrayList<>();
    private long headStart = -1;
    long walBytes;

    public void append(String series, long ts, double value) {
        if (headStart < 0) headStart = ts - ts % BLOCK_MS;
        if (ts >= headStart + BLOCK_MS) cutBlock(headStart + BLOCK_MS);
        head.computeIfAbsent(series, k -> new Gorilla.Chunk()).append(ts, value);
        wal.add(new long[]{ts, seriesIds.computeIfAbsent(series, k -> seriesIds.size())});
        walBytes += 8 + 8 + 4;                                      // registro do WAL: ts, valor, ref da série (sem compressão)
    }

    /** O head de [headStart, upTo) vira um bloco imutável; o WAL daquele trecho é descartado. */
    void cutBlock(long upTo) {
        long samples = 0, bytes = 0;
        for (Gorilla.Chunk c : head.values()) {
            samples += c.count();
            bytes += (c.bits() + 7) / 8;
        }
        if (samples > 0) blocks.add(new Block(headStart, upTo - 1, head.size(), samples, bytes));
        head.clear();
        wal.clear();
        walBytes = 0;
        headStart = upTo;
    }

    /** Crash: o head (memória) some. Na volta, reaplica o WAL. Devolve quantas amostras foram reaplicadas. */
    public int crashAndReplay() {
        int n = wal.size();
        head.clear();
        return n;   // reaplicar = reconstruir os chunks a partir dos registros; aqui só contamos
    }

    public long headSamples() {
        return head.values().stream().mapToLong(Gorilla.Chunk::count).sum();
    }

    public long headStart() {
        return headStart;
    }

    /** Quantos blocos uma consulta em [from, to] precisa abrir (o head conta como 1 se cruzar). */
    public int blocksTouched(long from, long to) {
        int n = 0;
        for (Block b : blocks) if (b.maxT() >= from && b.minT() <= to) n++;
        if (headStart <= to && headStart >= 0) n++;
        return n;
    }

    /** Compacta blocos vizinhos em blocos de {@code spanMs}. */
    public void compact(long spanMs) {
        Map<Long, long[]> agg = new TreeMap<>();
        for (Block b : blocks) {
            long k = b.minT() - b.minT() % spanMs;
            long[] a = agg.computeIfAbsent(k, x -> new long[3]);
            a[0] = Math.max(a[0], b.series());
            a[1] += b.samples();
            a[2] += b.bytes();
        }
        blocks.clear();
        agg.forEach((k, a) -> blocks.add(new Block(k, k + spanMs - 1, (int) a[0], a[1], a[2])));
    }

    /** Retenção: apaga blocos inteiros mais velhos que {@code cutoff}. */
    public int dropBefore(long cutoff) {
        int before = blocks.size();
        blocks.removeIf(b -> b.maxT() < cutoff);
        return before - blocks.size();
    }

    public long blockBytes() {
        return blocks.stream().mapToLong(Block::bytes).sum();
    }
}
