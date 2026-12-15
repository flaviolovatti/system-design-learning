package systemdesign.storage.btree;

import static systemdesign.common.Console.title;

import systemdesign.storage.lsmtree.Compaction;
import systemdesign.storage.lsmtree.LsmTree;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo da B+tree em 7 cenários.
 * Acompanhe a saída junto com docs/storage/30-btree.html.
 */
public class BTreeDemo {

    static final int PAGE = 8192;            // página de 8 KB, como no Postgres (o InnoDB usa 16 KB)
    static final int LEAF_ENTRY = 120;       // chave de 10 + valor de 100 + cabeçalho e ponteiro da linha
    static final int INTERNAL_ENTRY = 18;    // chave de 10 + ponteiro de 8

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_splits();
        scenario2_heightAndReads();
        scenario3_insertOrder();
        scenario4_writeAmplification();
        scenario5_rangeScan();
        scenario6_deletes();
        scenario7_vsLsm();
    }

    /** Folhas de 3 chaves e nós internos de 3 separadoras: cada split aparece. */
    static void scenario1_splits() {
        title("Cenário 1 — Splits passo a passo (folha com até 3 chaves, nó interno com até 3 separadoras)");
        BPlusTree t = new BPlusTree(3, 3, false, new BufferPool(1_000, PAGE));
        int lastHeight = 1;
        long lastSplits = 0;
        for (String k : List.of("50", "20", "80", "10", "30", "60", "90", "40", "70", "25", "35", "45", "55")) {
            t.put(k, "v");
            if (t.splits != lastSplits) {
                System.out.printf("  put %s → %d split(s)%s%n", k, t.splits - lastSplits, t.height() > lastHeight ? ", a RAIZ dividiu: altura " + t.height() : "");
                for (String line : t.render()) System.out.println("      " + line);
                lastSplits = t.splits;
                lastHeight = t.height();
            } else {
                System.out.printf("  put %s → cabe na folha%n", k);
            }
        }
        System.out.println("  » A árvore só cresce pela raiz: todas as folhas continuam na mesma profundidade (sempre balanceada).");
        System.out.println("  » As separadoras dos nós internos só orientam a busca; os valores ficam só nas folhas.");
    }

    /** Fanout alto = árvore baixa. Com os nós internos em cache, uma busca lê ~1 página do disco. */
    static void scenario2_heightAndReads() {
        title("Cenário 2 — Altura e páginas lidas por busca (páginas de 8 KB, 1 milhão de linhas)");
        BufferPool pool = new BufferPool(Integer.MAX_VALUE, PAGE);
        BPlusTree t = BPlusTree.forPage(PAGE, LEAF_ENTRY, INTERNAL_ENTRY, true, pool);
        List<Integer> ids = shuffled(1_000_000, 1);
        for (int id : ids) t.put(key(id), value(id, 0));
        long[] pc = t.pageCounts();
        System.out.printf("  capacidade por página: %d linhas numa folha · fanout %d num nó interno%n", t.leafCapacity, t.internalCapacity + 1);
        System.out.printf("  altura %d · %s folhas · %s páginas internas (%.2f%% do total)%n", t.height(), fmt(pc[0]), fmt(pc[1]), 100.0 * pc[1] / (pc[0] + pc[1]));
        System.out.println("  linhas que cabem em cada altura, com folhas 70% cheias:");
        double perLeaf = t.leafCapacity * 0.7, fan = (t.internalCapacity + 1) * 0.7;
        for (int h = 1; h <= 5; h++) System.out.printf("    altura %d: %s%n", h, human(perLeaf * Math.pow(fan, h - 1)));

        Random rnd = new Random(2);
        for (int[] cfg : new int[][]{{0, 0}, {1, 1}, {1, 10}}) {
            long internal = pc[1];
            int cap = cfg[0] == 0 ? 1 : (int) (internal + pc[0] * cfg[1] / 100);
            BufferPool p2 = new BufferPool(cap, PAGE);
            BPlusTree probe = rebuildWith(t, p2);
            for (int i = 0; i < 20_000; i++) probe.get(key(rnd.nextInt(1_000_000)));     // aquece
            p2.resetCounters();
            for (int i = 0; i < 20_000; i++) probe.get(key(rnd.nextInt(1_000_000)));
            String label = cfg[0] == 0 ? "sem cache (1 página no pool)" : "internas + " + cfg[1] + "% das folhas no pool";
            System.out.printf("  %-36s %5.2f páginas lidas do disco por busca%n", label, p2.pageReads / 20_000.0);
        }
        System.out.println("  » Páginas internas são 0,3% do total e todas as buscas passam por elas: ficam sempre em memória.");
        System.out.println("  » Com elas em cache, uma busca custa uma leitura de disco (a folha), seja a tabela de 1 milhão ou de 1 bilhão.");
    }

    /** Ordem de inserção muda a ocupação das páginas (e quantas páginas existem). */
    static void scenario3_insertOrder() {
        title("Cenário 3 — Ordem de inserção: 1 milhão de chaves");
        System.out.printf("  %-50s %10s %10s %10s%n", "", "folhas", "ocupação", "splits");
        for (int mode = 0; mode < 3; mode++) {
            BufferPool pool = new BufferPool(Integer.MAX_VALUE, PAGE);
            BPlusTree t = BPlusTree.forPage(PAGE, LEAF_ENTRY, INTERNAL_ENTRY, mode == 2, pool);
            List<Integer> ids = mode == 0 ? shuffled(1_000_000, 3) : sequential(1_000_000);
            for (int id : ids) t.put(key(id), value(id, 0));
            String label = mode == 0 ? "aleatória (UUID v4, e-mail)" : mode == 1 ? "sequencial, split ao meio" : "sequencial, split pela direita (auto-incremento)";
            System.out.printf("  %-50s %10s %9.1f%% %10s%n", label, fmt(t.pageCounts()[0]), 100 * t.leafFill(), fmt(t.splits));
        }
        System.out.println("  » Chaves aleatórias deixam as folhas ~69% cheias (ln 2): cada split abre espaço que só parte é preenchida.");
        System.out.println("  » Sequenciais com split ao meio deixam metade de cada página vazia para sempre: ninguém insere ali de novo.");
        System.out.println("  » Por isso bancos dividem a última página de outro jeito, e por isso auto-incremento e UUID v7 são bons para o índice clusterizado.");
    }

    /** Mudar 100 bytes custa uma página de 8 KB: o que o buffer pool e o checkpoint fazem com isso. */
    static void scenario4_writeAmplification() {
        title("Cenário 4 — Amplificação de escrita: 200 mil atualizações de 100 bytes numa tabela de 1 milhão");
        List<Map.Entry<String, String>> rows = new ArrayList<>();
        for (int i = 0; i < 1_000_000; i++) rows.add(Map.entry(key(i), value(i, 0)));
        System.out.printf("  %-52s %14s %10s %9s%n", "", "páginas gravadas", "WAL", "escrita");
        String[] labels = {"página inteira a cada atualização", "buffer pool + checkpoint a cada 10 mil", "buffer pool + checkpoint a cada 100 mil",
                "idem, com full page writes (Postgres)", "checkpoint a cada 10 mil, 90% nas mesmas 1% linhas"};
        for (int mode = 0; mode < labels.length; mode++) {
            BufferPool pool = new BufferPool(20_000, PAGE);
            BPlusTree t = BPlusTree.bulkLoad(rows, (PAGE - 96) / LEAF_ENTRY, (PAGE - 96) / INTERNAL_ENTRY, 0.9, pool);
            pool.writeThrough = mode == 0;
            pool.fullPageWrites = mode == 3;
            int every = mode == 2 || mode == 3 ? 100_000 : 10_000;
            Random rnd = new Random(4);
            long user = 0;
            for (int i = 1; i <= 200_000; i++) {
                int id = mode == 4 && rnd.nextDouble() < 0.9 ? rnd.nextInt(10_000) : rnd.nextInt(1_000_000);
                String v = value(id, i);
                t.put(key(id), v);
                user += key(id).length() + v.length();
                if (i % every == 0) pool.checkpoint();
            }
            double wa = (double) (pool.pageWrites * PAGE + pool.walBytes) / user;
            System.out.printf("  %-52s %14s %10s %8.1fx%n", labels[mode], fmt(pool.pageWrites), mb(pool.walBytes), wa);
        }
        System.out.println("  escrita = (páginas gravadas × 8 KB + WAL) ÷ bytes que mudaram");
        System.out.println("  » Gravar a página a cada mudança custa ~76x (8 KB por ~110 bytes). O WAL deixa adiar: a página vai para o disco no checkpoint.");
        System.out.println("  » Com atualizações espalhadas em 1 milhão de linhas, quase toda mudança cai numa página diferente:");
        System.out.println("    adiar ajuda pouco. Quando as mudanças se concentram, várias viram uma gravação só.");
        System.out.println("  » Full page writes: depois de cada checkpoint, a 1ª mudança de cada página põe a página inteira no WAL.");
    }

    /** Folhas encadeadas: um scan desce uma vez e anda para o lado. */
    static void scenario5_rangeScan() {
        title("Cenário 5 — Scan de intervalo × buscas pontuais (1 milhão de linhas, sem cache de folhas)");
        BufferPool pool = new BufferPool(Integer.MAX_VALUE, PAGE);
        BPlusTree base = BPlusTree.forPage(PAGE, LEAF_ENTRY, INTERNAL_ENTRY, true, pool);
        for (int id : shuffled(1_000_000, 5)) base.put(key(id), value(id, 0));
        BufferPool cold = new BufferPool(base.pageCounts()[1] > 0 ? (int) base.pageCounts()[1] + 2 : 2, PAGE);
        BPlusTree t = rebuildWith(base, cold);
        for (int i = 0; i < 1_000_000; i += 50) t.get(key(i));          // só as internas ficam quentes
        cold.resetCounters();
        List<Map.Entry<String, String>> rows = t.scan(key(400_000), 10_000);
        long scanReads = cold.pageReads;
        cold.resetCounters();
        Random rnd = new Random(6);
        for (int i = 0; i < 10_000; i++) t.get(key(400_000 + rnd.nextInt(10_000)));
        long pointReads = cold.pageReads;
        System.out.printf("  scan de %s linhas a partir de %s: %s páginas lidas (%s linhas por página)%n", fmt(rows.size()), key(400_000), fmt(scanReads), fmt(rows.size() / Math.max(1, scanReads)));
        System.out.printf("  as mesmas 10 mil linhas, uma busca de cada vez, em ordem aleatória: %s páginas lidas%n", fmt(pointReads));
        System.out.println("  » As folhas estão em ordem e encadeadas: depois de achar a primeira, o scan só segue o ponteiro \"próxima\".");
        System.out.println("  » Numa LSM tree, o mesmo scan junta uma fonte por SSTable (exemplo 18).");
    }

    /** Apagar não devolve páginas: o espaço fica reservado até um rebuild. */
    static void scenario6_deletes() {
        title("Cenário 6 — Deletes: apagar 70% das linhas, ao acaso");
        BufferPool pool = new BufferPool(Integer.MAX_VALUE, PAGE);
        BPlusTree t = BPlusTree.forPage(PAGE, LEAF_ENTRY, INTERNAL_ENTRY, true, pool);
        List<Integer> ids = shuffled(1_000_000, 7);
        for (int id : ids) t.put(key(id), value(id, 0));
        long leavesBefore = t.pageCounts()[0];
        double fillBefore = t.leafFill();
        for (int i = 0; i < 700_000; i++) t.delete(key(ids.get(i)));
        System.out.printf("  antes:  %s linhas · %s folhas · ocupação %.1f%% · %s%n", fmt(1_000_000), fmt(leavesBefore), 100 * fillBefore, mb(leavesBefore * PAGE));
        System.out.printf("  depois: %s linhas · %s folhas · ocupação %.1f%% · %s (o arquivo não diminui)%n", fmt(t.size()), fmt(t.pageCounts()[0]), 100 * t.leafFill(), mb(t.pageCounts()[0] * PAGE));
        BPlusTree rebuilt = BPlusTree.bulkLoad(t.allEntries(), t.leafCapacity, t.internalCapacity, 0.9, new BufferPool(Integer.MAX_VALUE, PAGE));
        System.out.printf("  rebuild (REINDEX / VACUUM FULL / OPTIMIZE TABLE, folhas 90%%): %s folhas · %s · altura %d%n",
                fmt(rebuilt.pageCounts()[0]), mb(rebuilt.pageCounts()[0] * PAGE), rebuilt.height());
        System.out.println("  » As páginas meio vazias continuam no arquivo e são relidas nos scans. Inserções na mesma faixa reaproveitam o espaço.");
        System.out.println("  » Reconstruir de baixo para cima a partir das linhas ordenadas é rápido e deixa as páginas cheias, mas trava ou duplica a tabela.");
    }

    /** A mesma carga do exemplo 18 numa B+tree e numa LSM tree (leveled). */
    static void scenario7_vsLsm() {
        title("Cenário 7 — B+tree × LSM tree: 200 mil escritas em 20 mil chaves (a carga do exemplo 18)");
        int keys = 20_000, writes = 200_000;
        BufferPool pool = new BufferPool(Integer.MAX_VALUE, PAGE);
        BPlusTree bt = BPlusTree.forPage(PAGE, LEAF_ENTRY, INTERNAL_ENTRY, true, pool);
        LsmTree lsm = LsmTree.inMemory(500, new Compaction.Leveled(4, 10, 500));
        Random rnd = new Random(7);
        long user = 0;
        for (int i = 0; i < writes; i++) {
            int k = i < keys ? i : rnd.nextInt(keys);
            String key = String.format("user:%05d", k), v = String.format("%-100s", "perfil " + k + " versão " + i);
            bt.put(key, v);
            lsm.put(key, v);
            user += key.length() + v.length() + 9;
            if ((i + 1) % 10_000 == 0) pool.checkpoint();
        }
        lsm.flush();
        double btWa = (double) pool.pageWrites * PAGE / user;
        long[] pc = bt.pageCounts();
        double btSpace = (double) (pc[0] + pc[1]) * PAGE / (keys * (10 + 100 + 9.0));

        BufferPool cached = new BufferPool((int) pc[1] + 1, PAGE);
        BPlusTree probe = rebuildWith(bt, cached);
        Random r2 = new Random(99);
        for (int i = 0; i < 5_000; i++) probe.get(String.format("user:%05d", r2.nextInt(keys)));
        cached.resetCounters();
        long lsmBlocks = 0;
        for (int i = 0; i < 5_000; i++) {
            String key = String.format("user:%05d", r2.nextInt(keys));
            probe.get(key);
            lsmBlocks += lsm.lookup(key, false).blockReads();
        }
        double btReads = cached.pageReads / 5_000.0, lsmReads = lsmBlocks / 5_000.0;
        cached.resetCounters();
        probe.scan("user:10000", 100);
        long btScan = cached.pageReads;
        int lsmScan = lsm.scan("user:10000", 100).tablesTouched();

        System.out.printf("  %-34s %14s %14s%n", "", "B+tree", "LSM (leveled)");
        System.out.printf("  %-34s %13.1fx %13.1fx%n", "escrita (sem contar o WAL)", btWa, lsm.stats().writeAmplification());
        System.out.printf("  %-34s %13.1fx %13.1fx%n", "espaço (disco ÷ dados vivos)", btSpace, lsm.spaceAmplification());
        System.out.printf("  %-34s %14.2f %14.2f%n", "leituras de disco por busca", btReads, lsmReads);
        System.out.printf("  %-34s %14s %14s%n", "scan de 100 chaves lê", btScan + " folhas", lsmScan + " SSTables");
        System.out.printf("  B+tree: altura %d, %s folhas %.0f%% cheias; checkpoint a cada 10 mil escritas%n", bt.height(), fmt(pc[0]), 100 * bt.leafFill());
        System.out.println("  » Aqui a B+tree escreve MENOS: a tabela inteira tem ~300 páginas, e as 10 mil escritas entre dois checkpoints");
        System.out.println("    caem nas mesmas páginas, gravadas uma vez por checkpoint. Numa tabela grande com mudanças espalhadas (cenário 4),");
        System.out.println("    cada mudança custa uma página: 57x. Qual escreve menos depende do tamanho e do padrão de acesso, não só da estrutura.");
        System.out.println("  » E o tipo de escrita difere: a B+tree grava páginas espalhadas (aleatória); a LSM, arquivos inteiros (sequencial).");
        System.out.println("  » Espaço 1,0x porque as 20 mil chaves entraram em ordem (folhas cheias); com chaves aleatórias seriam ~1,45x (folhas a 69%).");
        System.out.println("  » Na leitura e no scan, a B+tree é direta: uma folha por busca, folhas vizinhas no scan.");
    }

    // ---------- helpers ----------

    /** Mesma árvore (mesmas páginas e ids), contando I/O num outro buffer pool. */
    static BPlusTree rebuildWith(BPlusTree t, BufferPool pool) {
        return BPlusTree.bulkLoad(t.allEntries(), t.leafCapacity, t.internalCapacity, t.leafFill(), pool);
    }

    static String key(int id) {
        return String.format("k%09d", id);
    }

    static String value(int id, int version) {
        return String.format("%-100s", "linha " + id + " v" + version);
    }

    static List<Integer> shuffled(int n, long seed) {
        List<Integer> l = sequential(n);
        Collections.shuffle(l, new Random(seed));
        return l;
    }

    static List<Integer> sequential(int n) {
        List<Integer> l = new ArrayList<>(n);
        for (int i = 0; i < n; i++) l.add(i);
        return l;
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String mb(long bytes) {
        return bytes >= 1L << 30 ? String.format("%.2f GB", bytes / (double) (1L << 30)) : String.format("%.1f MB", bytes / 1048576.0);
    }

    static String human(double n) {
        if (n >= 1e9) return String.format("%.1f bilhões", n / 1e9);
        if (n >= 1e6) return String.format("%.1f milhões", n / 1e6);
        if (n >= 1e3) return String.format("%.1f mil", n / 1e3);
        return String.format("%.0f", n);
    }
}
