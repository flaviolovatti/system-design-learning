package systemdesign.dataprocessing.columnar;

import static systemdesign.common.Console.title;

import systemdesign.dataprocessing.columnar.Encodings.Kind;

import java.util.Arrays;
import java.util.Locale;

/**
 * Demo de armazenamento colunar e compressão em 7 cenários.
 * Acompanhe a saída junto com docs/dataprocessing/44-columnar-storage.html.
 *
 * Uma tabela de vendas de 2025: 1 milhão de linhas e 16 colunas. A consulta de referência é
 * "faturamento por região numa semana": lê 3 das 16 colunas.
 */
public class ColumnarDemo {

    static final int N = 1_000_000;
    static final long MARCH_10 = 20_089 + 68, MARCH_16 = 20_089 + 74;   // uma semana comum de março

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        SalesTable t = SalesTable.generate(N, 44);
        SalesTable sorted = t.sortedBy(SalesTable.REGION, SalesTable.CATEGORY, SalesTable.DATE);
        scenario1_rowsVsColumns(t);
        Kind[] best = scenario2_encodings(t);
        scenario3_sortOrder(t, sorted);
        scenario4_zoneMaps(t, sorted);
        scenario5_funnel(t, best);
        scenario6_vectorized(t);
        scenario7_writes(t, best);
    }

    /** Ler 3 colunas de uma tabela guardada por linha obriga a ler as 16. */
    static void scenario1_rowsVsColumns(SalesTable t) {
        title("Cenário 1 — Por linha × por coluna: \"faturamento por região de 10 a 16 de março\"");
        Scans.RowStore rs = new Scans.RowStore(t);
        int w = SalesTable.rowWidth();
        long colBytes = (long) N * (SalesTable.COLUMNS[SalesTable.DATE].width() + SalesTable.COLUMNS[SalesTable.REGION].width()
                + SalesTable.COLUMNS[SalesTable.TOTAL].width());
        Scans.Result a = Scans.rowScan(rs, MARCH_10, MARCH_16), b = Scans.columnScan(t, MARCH_10, MARCH_16);
        double rowMs = Scans.bestMs(5, () -> Scans.rowScan(rs, MARCH_10, MARCH_16));
        double colMs = Scans.bestMs(5, () -> Scans.columnScan(t, MARCH_10, MARCH_16));
        System.out.printf("  tabela: %s linhas × %d colunas · uma linha ocupa %d bytes · %s no total%n", fmt(N), SalesTable.COLUMNS.length, w, mb((long) N * w));
        System.out.printf("  %-38s %14s %24s%n", "", "bytes lidos", "tempo (nesta máquina)");
        System.out.printf("  %-38s %14s %21.1f ms%n", "por linha (lê as 16)", mb((long) N * w), rowMs);
        System.out.printf("  %-38s %14s %21.1f ms%n", "por coluna (lê data, região, total)", mb(colBytes), colMs);
        System.out.printf("  mesmas respostas: %s · %s vendas na semana%n", Arrays.equals(a.sumByRegion(), b.sumByRegion()) ? "sim" : "NÃO", fmt(a.rowsMatched()));
        for (int i = 0; i < SalesTable.REGIONS.length; i++) System.out.printf("    %-13s R$ %,.2f%n", SalesTable.REGIONS[i], a.sumByRegion()[i] / 100.0);
        System.out.printf("  » A consulta usa 24 dos %d bytes de cada linha (%.0f%%). Guardando por coluna, o resto nem sai do disco.%n", w, 100.0 * 24 / w);
        System.out.println("  » Os tempos são com tudo já na memória: a linha toca uma linha de cache por venda só para ler a data.");
        System.out.println("    Lendo do disco ou da rede (o caso de um data warehouse), a diferença segue os bytes lidos.");
    }

    /** Cada coluna escolhe a codificação que mais encolhe os seus valores. */
    static Kind[] scenario2_encodings(SalesTable t) {
        title("Cenário 2 — Codificações por coluna (linhas em ordem de chegada)");
        System.out.printf("  %-11s %10s %10s %10s %10s %10s %10s  %-6s %7s%n", "coluna", "PLAIN", "DICT", "RLE", "DELTA", "FOR", "", "melhor", "fator");
        Kind[] best = new Kind[SalesTable.COLUMNS.length];
        long plainTotal = 0, bestTotal = 0;
        boolean allOk = true;
        for (int c = 0; c < SalesTable.COLUMNS.length; c++) {
            SalesTable.Column col = SalesTable.COLUMNS[c];
            long[] v = t.cols[c];
            StringBuilder row = new StringBuilder(String.format("  %-11s", col.name()));
            int plain = 0, bestSize = Integer.MAX_VALUE;
            for (Kind k : Kind.values()) {
                boolean dictTooBig = k == Kind.DICT && Encodings.distinctCount(v) > 65_536;
                if (dictTooBig) {
                    row.append(String.format(" %10s", "—"));
                    continue;
                }
                byte[] enc = Encodings.encode(k, v, col);
                allOk &= Arrays.equals(Encodings.decode(k, enc, v.length, col), v);
                row.append(String.format(" %10s", kb(enc.length)));
                if (k == Kind.PLAIN) plain = enc.length;
                if (enc.length < bestSize) {
                    bestSize = enc.length;
                    best[c] = k;
                }
            }
            plainTotal += plain;
            bestTotal += bestSize;
            System.out.printf("%s %10s  %-6s %6.1fx%n", row, "", best[c], (double) plain / bestSize);
        }
        System.out.printf("  total: %s sem compressão → %s com a melhor codificação de cada coluna (%.1fx)%n", mb(plainTotal), mb(bestTotal), (double) plainTotal / bestTotal);
        System.out.printf("  todas as codificações decodificam de volta para os mesmos valores: %s%n", allOk ? "sim" : "NÃO");
        System.out.printf("  exemplos: região tem %d valores (%d bits por linha no FOR); data num bloco de 8.192 linhas varia %d bits; order_id, %d bits%n",
                SalesTable.REGIONS.length, Encodings.forBits(t.cols[SalesTable.REGION], 0), Encodings.forBits(t.cols[SalesTable.DATE], 0), Encodings.forBits(t.cols[SalesTable.ORDER_ID], 0));
        System.out.println("  » Texto repetido vira código de poucos bits; datas e ids que crescem viram diferenças pequenas.");
        System.out.println("  » cliente e produto quase não encolhem: valores espalhados, sem repetição nem ordem. Nenhuma codificação faz milagre.");
        return best;
    }

    /** Ordenar a tabela muda quanto cada coluna comprime. */
    static void scenario3_sortOrder(SalesTable t, SalesTable sorted) {
        title("Cenário 3 — Ordem das linhas: chegada × ordenada por (região, categoria, data)");
        System.out.printf("  %-11s %16s %16s%n", "coluna", "ordem de chegada", "ordenada");
        long a = 0, b = 0;
        for (int c = 0; c < SalesTable.COLUMNS.length; c++) {
            SalesTable.Column col = SalesTable.COLUMNS[c];
            int sa = Encodings.size(Encodings.best(t.cols[c], col), t.cols[c], col);
            int sb = Encodings.size(Encodings.best(sorted.cols[c], col), sorted.cols[c], col);
            a += sa;
            b += sb;
            if (c == SalesTable.REGION || c == SalesTable.CATEGORY || c == SalesTable.DATE || c == SalesTable.ORDER_ID || c == SalesTable.TIME)
                System.out.printf("  %-11s %16s %16s   (%s → %s)%n", col.name(), kb(sa), kb(sb), Encodings.best(t.cols[c], col), Encodings.best(sorted.cols[c], col));
        }
        System.out.printf("  %-11s %16s %16s%n", "tabela", mb(a), mb(b));
        System.out.println("  » Região ordenada vira 5 corridas: o RLE guarda 5 pares. Categoria dentro de região também encolhe.");
        System.out.printf("  » Mas order_id, hora e data, que cresciam com o tempo, ficam embaralhados e crescem: no total a tabela ficou %.0f%% %s.%n", Math.abs(100.0 * (b - a) / a), b > a ? "maior" : "menor");
        System.out.println("    A ordem é uma escolha: favorece as colunas da chave de ordenação e as consultas que filtram por elas.");
    }

    /** Mínimo e máximo por bloco: pular blocos inteiros sem ler. */
    static void scenario4_zoneMaps(SalesTable t, SalesTable sorted) {
        title("Cenário 4 — Zone maps (mínimo e máximo por bloco de 8.192 linhas)");
        int blocks = (N + Encodings.BLOCK - 1) / Encodings.BLOCK;
        System.out.printf("  %d blocos · %-38s %18s %18s%n", blocks, "consulta", "ordem de chegada", "por região");
        System.out.printf("  %-47s %18s %18s%n", "data entre 10 e 16 de março", blocksRead(t, SalesTable.DATE, MARCH_10, MARCH_16), blocksRead(sorted, SalesTable.DATE, MARCH_10, MARCH_16));
        System.out.printf("  %-47s %18s %18s%n", "região = Sul", blocksRead(t, SalesTable.REGION, 4, 4), blocksRead(sorted, SalesTable.REGION, 4, 4));
        System.out.printf("  %-47s %18s %18s%n", "data = 28/11 (Black Friday)", blocksRead(t, SalesTable.DATE, 20_089 + 331, 20_089 + 331), blocksRead(sorted, SalesTable.DATE, 20_089 + 331, 20_089 + 331));
        System.out.println("  » Um zone map só ajuda se os valores da coluna estiverem agrupados nos blocos. Em ordem de chegada, a data");
        System.out.println("    está; a região não. Ordenar por região inverte: ganha a região, perde a data. Por isso tabelas analíticas");
        System.out.println("    escolhem a chave de ordenação pelas consultas mais comuns (ORDER BY do ClickHouse, sort key do Redshift).");
    }

    /** Do disco inteiro até só o necessário: projeção, compressão e pushdown do filtro. */
    static void scenario5_funnel(SalesTable t, Kind[] best) {
        title("Cenário 5 — Quanto a consulta lê do disco, passo a passo");
        long rowBytes = (long) N * SalesTable.rowWidth();
        int[] used = {SalesTable.DATE, SalesTable.REGION, SalesTable.TOTAL};
        long proj = 0, comp = 0, pushed = 0;
        int blocks = (N + Encodings.BLOCK - 1) / Encodings.BLOCK, read = 0;
        for (int c : used) proj += (long) N * SalesTable.COLUMNS[c].width();
        for (int b = 0; b < blocks; b++) {
            int from = b * Encodings.BLOCK, to = Math.min(N, from + Encodings.BLOCK);
            long[] d = Arrays.copyOfRange(t.cols[SalesTable.DATE], from, to);
            long min = Arrays.stream(d).min().orElseThrow(), max = Arrays.stream(d).max().orElseThrow();
            boolean hit = max >= MARCH_10 && min <= MARCH_16;
            if (hit) read++;
            for (int c : used) {
                long[] slice = Arrays.copyOfRange(t.cols[c], from, to);
                int s = Encodings.size(best[c], slice, SalesTable.COLUMNS[c]);
                comp += s;
                if (hit) pushed += s;
            }
        }
        System.out.printf("  %-58s %12s %9s%n", "", "bytes lidos", "da tabela");
        System.out.printf("  %-58s %12s %8.1f%%%n", "por linha: a tabela inteira", mb(rowBytes), 100.0);
        System.out.printf("  %-58s %12s %8.1f%%%n", "projeção: só as 3 colunas usadas", mb(proj), 100.0 * proj / rowBytes);
        System.out.printf("  %-58s %12s %8.2f%%%n", "+ compressão (codificação de cada coluna, por bloco)", kb(comp), 100.0 * comp / rowBytes);
        System.out.printf("  %-58s %12s %8.3f%%%n", "+ filtro empurrado: só os " + read + " blocos de " + blocks + " com março", kb(pushed), 100.0 * pushed / rowBytes);
        System.out.printf("  » De %s para %s: %,.0f vezes menos. O motor pede ao armazenamento só o que vai usar.%n", mb(rowBytes), kb(pushed), (double) rowBytes / pushed);
    }

    /** O mesmo trabalho, com e sem interpretação por linha. */
    static void scenario6_vectorized(SalesTable t) {
        title("Cenário 6 — Execução: tupla a tupla × vetorizada (mesmos 3 arrays, ano inteiro de 2025)");
        long from = 20_089, to = 20_089 + 364;
        Scans.Result a = Scans.tupleAtATime(t, from, to), b = Scans.vectorized(t, from, to), c = Scans.columnScan(t, from, to);
        double tupleMs = Scans.bestMs(7, () -> Scans.tupleAtATime(t, from, to));
        double vecMs = Scans.bestMs(7, () -> Scans.vectorized(t, from, to));
        double loopMs = Scans.bestMs(7, () -> Scans.columnScan(t, from, to));
        System.out.printf("  %-48s %10s %18s%n", "", "tempo", "linhas por segundo");
        System.out.printf("  %-48s %7.1f ms %18s%n", "tupla a tupla (árvore de expressões por linha)", tupleMs, fmt((long) (N / tupleMs * 1000)));
        System.out.printf("  %-48s %7.1f ms %18s%n", "vetorizado (lotes de 1.024, vetor de seleção)", vecMs, fmt((long) (N / vecMs * 1000)));
        System.out.printf("  %-48s %7.1f ms %18s%n", "laço escrito à mão (o limite)", loopMs, fmt((long) (N / loopMs * 1000)));
        System.out.printf("  mesmas respostas: %s · tempos medidos nesta máquina, variam a cada execução%n",
                Arrays.equals(a.sumByRegion(), b.sumByRegion()) && Arrays.equals(b.sumByRegion(), c.sumByRegion()) ? "sim" : "NÃO");
        System.out.println("  » Aqui a JIT do Java vê que cada nó da árvore tem um tipo só, elimina as chamadas virtuais, e o tupla a tupla");
        System.out.println("    empata com o laço à mão; o vetorizado, com o passo extra do vetor de seleção, sai até um pouco mais lento.");
        System.out.println("  » Num motor de verdade, com dezenas de tipos, nulos e operadores trocados a cada consulta, a JIT não consegue");
        System.out.println("    isso e a interpretação por linha domina. Os lotes dividem esse custo por 1.024 (DuckDB, ClickHouse, Velox).");
    }

    /** Escrever linha a linha numa coluna comprimida é caro; por isso há o delta store. */
    static void scenario7_writes(SalesTable t, Kind[] best) {
        title("Cenário 7 — Escrever: 100 mil vendas chegando uma por vez");
        int inserts = 100_000;
        SalesTable incoming = SalesTable.generate(inserts, 4444);
        double[] bytesPerRow = new double[SalesTable.COLUMNS.length];
        for (int c = 0; c < bytesPerRow.length; c++) bytesPerRow[c] = (double) Encodings.size(best[c], t.cols[c], SalesTable.COLUMNS[c]) / N;
        double perRowAllCols = Arrays.stream(bytesPerRow).sum();
        // ingênuo: cada inserção recodifica o bloco aberto de cada uma das 16 colunas
        double naive = 0;
        for (int i = 0; i < inserts; i++) naive += ((i % Encodings.BLOCK) + 1) * perRowAllCols;
        // delta store: as linhas ficam num buffer por linha; a cada 8.192, um bloco é codificado uma vez
        long delta = 0;
        for (int from = 0; from < inserts; from += Encodings.BLOCK) {
            int to = Math.min(inserts, from + Encodings.BLOCK);
            for (int c = 0; c < SalesTable.COLUMNS.length; c++)
                delta += Encodings.size(best[c], Arrays.copyOfRange(incoming.cols[c], from, to), SalesTable.COLUMNS[c]);
        }
        long deltaBuffer = (long) inserts * SalesTable.rowWidth();
        System.out.printf("  %-52s %16s %16s%n", "", "pedaços tocados", "bytes gravados");
        System.out.printf("  %-52s %16s %16s%n", "por linha: anexa a linha na página atual", fmt(inserts) + " × 1", mb((long) inserts * SalesTable.rowWidth()));
        System.out.printf("  %-52s %16s %16s%n", "por coluna, ingênuo: recodifica o bloco aberto (estim.)", fmt(inserts) + " × 16", mb((long) naive));
        System.out.printf("  %-52s %16s %16s%n", "por coluna + delta store (buffer por linha, 8.192/bloco)", fmt((inserts + Encodings.BLOCK - 1) / Encodings.BLOCK) + " × 16", mb(deltaBuffer) + " + " + kb(delta));
        System.out.printf("  bytes por linha comprimida, somando as 16 colunas: %.1f (contra %d sem compressão)%n", perRowAllCols, SalesTable.rowWidth());
        int statusBlock = Encodings.size(best[SalesTable.STATUS], Arrays.copyOfRange(t.cols[SalesTable.STATUS], 0, Encodings.BLOCK), SalesTable.COLUMNS[SalesTable.STATUS]);
        System.out.printf("  atualizar o status de 1 venda: por linha, regrava 1 página (8 KB); por coluna, recodifica o bloco de status (%s)%n", kb(statusBlock));
        System.out.println("    ou marca a linha como apagada e reinsere no delta store, que a compactação junta depois (como a LSM do 18).");
        System.out.println("  » OLTP (muitas escritas pequenas) prefere linhas; OLAP (poucas consultas que varrem muito) prefere colunas.");
        System.out.println("  » O ingênuo é uma estimativa: os bytes por linha medidos acima × o tamanho do bloco aberto a cada inserção.");
    }

    // ---------- helpers ----------

    static String blocksRead(SalesTable t, int col, long lo, long hi) {
        int blocks = (N + Encodings.BLOCK - 1) / Encodings.BLOCK, read = 0;
        for (int b = 0; b < blocks; b++) {
            long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
            for (int i = b * Encodings.BLOCK; i < Math.min(N, (b + 1) * Encodings.BLOCK); i++) {
                min = Math.min(min, t.cols[col][i]);
                max = Math.max(max, t.cols[col][i]);
            }
            if (max >= lo && min <= hi) read++;
        }
        return read + " de " + blocks;
    }

    static String kb(long bytes) {
        return bytes >= 1024 * 1024 ? mb(bytes) : String.format("%.1f KB", bytes / 1024.0);
    }

    static String mb(long bytes) {
        return String.format("%.1f MB", bytes / 1048576.0);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
