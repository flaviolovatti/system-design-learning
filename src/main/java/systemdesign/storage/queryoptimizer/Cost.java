package systemdesign.storage.queryoptimizer;

/**
 * Modelo de custo no estilo do Postgres, em "unidades de custo" (1 = ler uma página em sequência).
 * Os mesmos pesos servem para a estimativa (com linhas estimadas) e para o custo medido
 * (com as páginas e tuplas que o executor de fato contou).
 */
final class Cost {
    static final double SEQ = 1.0;          // seq_page_cost
    static final double RPC = 4.0;          // random_page_cost (padrão)
    static final double CPU_TUPLE = 0.01;   // cpu_tuple_cost
    static final double CPU_INDEX = 0.005;  // cpu_index_tuple_cost
    static final double CPU_OP = 0.0025;    // cpu_operator_cost
    static final int WORK_MEM_ROWS = 104_857; // work_mem de 4 MB com 40 bytes por linha na tabela hash
    static final double PLANNING = 1000 * CPU_OP * 2; // estimativa do próprio Postgres para planejar (1 tabela): 5

    private Cost() {
    }

    /** Contadores do executor. */
    static final class Meter {
        long seq, rand, tup, idx, ops;

        double cost() {
            return cost(RPC);
        }

        double cost(double rpc) {
            return seq * SEQ + rand * rpc + tup * CPU_TUPLE + idx * CPU_INDEX + ops * CPU_OP;
        }
    }

    /**
     * Um fluxo de leituras de página: a mesma página de antes não custa nada, a seguinte custa
     * uma leitura sequencial, qualquer outra custa uma leitura aleatória. Sem buffer pool:
     * é o custo "a frio".
     */
    static final class Stream {
        private final Meter m;
        private long last = Long.MIN_VALUE / 2;

        Stream(Meter m) {
            this.m = m;
        }

        void read(long page) {
            if (page == last) return;
            if (page == last + 1) m.seq++; else m.rand++;
            last = page;
        }
    }

    // ---------------- estimativas (fórmulas simplificadas do costsize.c) ----------------

    static double seqScan(double pages, double rows, int quals) {
        return pages * SEQ + rows * (CPU_TUPLE + quals * CPU_OP);
    }

    /** Mackert-Lohman: páginas distintas lidas ao buscar n tuplas espalhadas em t páginas (tabela cabe no cache efetivo). */
    static double mlPages(double t, double n) {
        return Math.ceil(Math.min(2 * t * n / (2 * t + n), t));
    }

    static double indexPart(double sel, double rows, double leafPages, double rpc) {
        double tuples = sel * rows;
        double idxPages = Math.max(1, Math.ceil(sel * leafPages));
        return idxPages * rpc + tuples * (CPU_INDEX + CPU_OP);
    }

    /** Index scan: interpola entre o pior caso (cada tupla numa página aleatória) e o melhor (páginas contíguas) por correlação². */
    static double indexScan(double sel, double rows, double pages, double leafPages, double corr, double rpc) {
        double tuples = sel * rows;
        double maxIO = mlPages(pages, tuples) * rpc;
        double minPages = Math.ceil(sel * pages);
        double minIO = rpc + Math.max(0, minPages - 1) * SEQ;
        double io = maxIO + corr * corr * (minIO - maxIO);
        return indexPart(sel, rows, leafPages, rpc) + io + tuples * CPU_TUPLE;
    }

    /** Bitmap heap scan: lê cada página uma vez, em ordem; o custo por página cai de rpc para seq conforme a fração lida. */
    static double bitmapScan(double sel, double rows, double pages, double leafPages, double rpc) {
        double tuples = sel * rows;
        double pf = mlPages(pages, tuples);
        double perPage = pf >= 2 ? rpc - (rpc - SEQ) * Math.sqrt(pf / pages) : rpc;
        return indexPart(sel, rows, leafPages, rpc) + pf * perPage + tuples * (CPU_TUPLE + CPU_OP);
    }

    /** Index-only scan com a visibility map toda marcada: não vai ao heap. */
    static double indexOnly(double sel, double rows, double leafPages, double rpc) {
        return indexPart(sel, rows, leafPages, rpc) + sel * rows * CPU_TUPLE;
    }

    /** Nested loop com índice no lado interno: uma folha e uma página de heap aleatórias por linha de fora. */
    static double indexNestedLoop(double outer) {
        return outer * (2 * RPC + CPU_INDEX + CPU_OP + CPU_TUPLE);
    }

    /** Hash join construindo a tabela hash com o lado de fora (o menor) e varrendo o de dentro. */
    static double hashJoin(double outer, double innerPages, double innerRows, double out) {
        return innerPages * SEQ + innerRows * (CPU_TUPLE + CPU_OP) + outer * CPU_OP + out * CPU_TUPLE;
    }

    // ---------------- execução medida ----------------

    static void seqScanExec(Meter m, int pages, int rows, int quals) {
        m.seq += pages;
        m.tup += rows;
        m.ops += (long) rows * quals;
    }

    /** Percorre as entradas [from, to) do índice e busca cada linha no heap. */
    static void indexScanExec(Meter m, Index ix, int from, int to) {
        Stream leaf = new Stream(m), heap = new Stream(m);
        for (int i = from; i < to; i++) {
            leaf.read(i / Index.PER_LEAF);
            heap.read(ix.row(i) / ix.rowsPerPage);
            m.idx++;
            m.ops++;
            m.tup++;
        }
    }

    static void bitmapScanExec(Meter m, Index ix, int from, int to, int heapPages) {
        Stream leaf = new Stream(m);
        boolean[] mark = new boolean[heapPages];
        for (int i = from; i < to; i++) {
            leaf.read(i / Index.PER_LEAF);
            mark[ix.row(i) / ix.rowsPerPage] = true;
            m.idx++;
            m.ops++;
        }
        Stream heap = new Stream(m);
        for (int p = 0; p < heapPages; p++) if (mark[p]) heap.read(p);
        m.tup += to - from;
        m.ops += to - from; // recheck da condição em cada tupla
    }

    static void indexOnlyExec(Meter m, Index ix, int from, int to) {
        Stream leaf = new Stream(m);
        for (int i = from; i < to; i++) {
            leaf.read(i / Index.PER_LEAF);
            m.idx++;
            m.ops++;
            m.tup++;
        }
    }
}
