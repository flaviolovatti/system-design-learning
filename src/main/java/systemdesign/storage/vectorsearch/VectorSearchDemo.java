package systemdesign.storage.vectorsearch;

import static systemdesign.common.Console.title;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.function.IntPredicate;

/**
 * Demo de busca vetorial em 8 cenários.
 * Acompanhe a saída junto com docs/storage/64-vector-search.html.
 *
 * Os "embeddings" são sintéticos: N vetores normalizados de 64 dimensões em torno de 100 centros
 * (como documentos agrupados por assunto). As consultas vêm do mesmo processo e não estão na base.
 * Os tempos são medidos nesta máquina e variam; as contagens (distâncias calculadas, recall) não.
 */
public class VectorSearchDemo {

    static final int N = 20_000, DIM = 64, CLUSTERS = 100, Q = 200, K = 10;
    static final double SPREAD = 1.5;

    static float[][] base, queries;
    static int[][] truth;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        float[][] all = Vectors.clustered(N + Q, DIM, CLUSTERS, SPREAD, 64);
        base = Arrays.copyOfRange(all, 0, N);
        queries = Arrays.copyOfRange(all, N, N + Q);
        scenario1_bruteForce();
        scenario2_dimensionality();
        scenario3_ivf();
        Hnsw h = scenario4_hnsw();
        scenario5_parameterM();
        scenario6_quantization();
        scenario7_filters(h);
        scenario8_deletes(h);
    }

    static void scenario1_bruteForce() {
        title("Cenário 1 — Força bruta: a verdade, e quanto ela custa (N = 20 mil, 64 dimensões)");
        BruteForce bf = new BruteForce();
        truth = new int[Q][];
        for (int i = 0; i < 20; i++) bf.search(base, queries[i], K, null);   // aquece a JIT
        bf.comparisons = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < Q; i++) truth[i] = bf.search(base, queries[i], K, null);
        double ms = (System.nanoTime() - t0) / 1e6 / Q;
        System.out.printf("  distâncias por consulta: %s · tempo por consulta: %.2f ms (medido nesta máquina)%n", fmt(bf.comparisons / Q), ms);
        System.out.printf("  memória dos vetores: %s (%d × %d floats de 4 bytes)%n", mb((long) N * DIM * 4), N, DIM);
        System.out.println("  projeção linear para outros tamanhos (mesma máquina, uma thread):");
        for (long n : new long[]{1_000_000L, 10_000_000L, 100_000_000L}) {
            System.out.printf("    N = %-11s → %8.0f ms por consulta · %s de vetores%n", fmt(n), ms * n / N, mb(n * DIM * 4));
        }
        System.out.printf("  » Força bruta é exata e simples, mas o custo cresce com N: com 10 milhões, cada consulta leria %s.%n", mb(10_000_000L * DIM * 4));
    }

    static void scenario2_dimensionality() {
        title("Cenário 2 — A maldição da dimensionalidade: as distâncias se concentram");
        Random rnd = new Random(2);
        System.out.printf("  %6s %22s %26s%n", "dim", "(máx − mín) / mín", "mais perto ÷ mais longe");
        for (int d : new int[]{2, 8, 32, 128, 512}) {
            float[][] pts = Vectors.uniform(2_000, d, rnd);
            float[][] qs = Vectors.uniform(50, d, rnd);
            double contrast = 0, ratio = 0;
            for (float[] q : qs) {
                double lo = Double.MAX_VALUE, hi = 0;
                for (float[] p : pts) {
                    double x = Math.sqrt(Vectors.l2(q, p));
                    lo = Math.min(lo, x);
                    hi = Math.max(hi, x);
                }
                contrast += (hi - lo) / lo;
                ratio += lo / hi;
            }
            System.out.printf("  %6d %22.2f %26.2f%n", d, contrast / qs.length, ratio / qs.length);
        }
        System.out.println("  (2.000 pontos uniformes no cubo [0,1]^d, média de 50 consultas)");
        System.out.println("  » Em 512 dimensões, o ponto mais próximo está quase tão longe quanto o mais distante.");
        System.out.println("  » Índices por divisão do espaço (k-d tree) deixam de podar. Embeddings reais só funcionam porque têm estrutura (grupos).");
    }

    static void scenario3_ivf() {
        title("Cenário 3 — IVF: k-means em 128 células, abre só as nprobe mais próximas");
        Ivf ivf = new Ivf();
        long t0 = System.nanoTime();
        ivf.train(base, 128, 10, 8_000, 3);
        double trainMs = (System.nanoTime() - t0) / 1e6;
        int maxList = Arrays.stream(ivf.lists).mapToInt(l -> l.length).max().orElse(0);
        System.out.printf("  treino: %.0f ms · lista média %d vetores, maior %d%n", trainMs, N / 128, maxList);
        System.out.printf("  %7s %12s %22s%n", "nprobe", "recall@10", "distâncias/consulta");
        for (int np : new int[]{1, 2, 4, 8, 16, 32}) {
            ivf.comparisons = 0;
            double rec = 0;
            for (int i = 0; i < Q; i++) rec += Vectors.recall(ivf.search(base, queries[i], K, np), truth[i]);
            System.out.printf("  %7d %11.1f%% %22s%n", np, 100 * rec / Q, fmt(ivf.comparisons / Q));
        }
        System.out.println("  » Com nprobe = 1, o vizinho verdadeiro muitas vezes está na célula ao lado, que não foi aberta.");
    }

    static Hnsw scenario4_hnsw() {
        title("Cenário 4 — HNSW (M = 16, efConstruction = 100): recall × custo ao variar efSearch");
        Hnsw h = new Hnsw(base, 16, 100, 4);
        long t0 = System.nanoTime();
        h.build();
        double buildS = (System.nanoTime() - t0) / 1e9;
        long linkBytes = h.edges() * 4;
        System.out.printf("  construção: %.1f s · %d camadas · nós por camada: ", buildS, h.maxLevel() + 1);
        for (int l = 0; l <= h.maxLevel(); l++) System.out.print(fmt(h.nodesAtLevel(l)) + (l < h.maxLevel() ? " / " : "\n"));
        System.out.printf("  memória: vetores %s + arestas %s (%,.1f vizinhos por nó, em média)%n", mb((long) N * DIM * 4), mb(linkBytes), (double) h.edges() / N);
        for (int i = 0; i < 50; i++) h.search(queries[i], K, 64, null);   // aquece
        System.out.printf("  %9s %12s %22s %18s%n", "efSearch", "recall@10", "distâncias/consulta", "tempo/consulta");
        long d80 = 0;
        double r80 = 0;
        for (int ef : new int[]{10, 20, 40, 80, 160, 320}) {
            h.distances = 0;
            double rec = 0;
            long t1 = System.nanoTime();
            for (int i = 0; i < Q; i++) rec += Vectors.recall(h.search(queries[i], K, ef, null), truth[i]);
            double us = (System.nanoTime() - t1) / 1e3 / Q;
            System.out.printf("  %9d %11.1f%% %22s %15.0f µs%n", ef, 100 * rec / Q, fmt(h.distances / Q), us);
            if (ef == 80) { d80 = h.distances / Q; r80 = 100 * rec / Q; }
        }
        System.out.printf("  » Com efSearch = 80, calcula %s distâncias (%.1f%% da base) e acha %.1f%% dos 10 vizinhos. efSearch se ajusta por consulta, sem reconstruir.%n", fmt(d80), 100.0 * d80 / N, r80);
        return h;
    }

    static void scenario5_parameterM() {
        title("Cenário 5 — O parâmetro M: vizinhos por nó (efConstruction = 100, efSearch = 64)");
        System.out.printf("  %4s %12s %22s %14s %12s%n", "M", "recall@10", "distâncias/consulta", "arestas", "construção");
        for (int m : new int[]{4, 8, 16, 32}) {
            Hnsw h = new Hnsw(base, m, 100, 5);
            long t0 = System.nanoTime();
            h.build();
            double s = (System.nanoTime() - t0) / 1e9;
            h.distances = 0;
            double rec = 0;
            for (int i = 0; i < Q; i++) rec += Vectors.recall(h.search(queries[i], K, 64, null), truth[i]);
            System.out.printf("  %4d %11.1f%% %22s %14s %10.1f s%n", m, 100 * rec / Q, fmt(h.distances / Q), mb(h.edges() * 4), s);
        }
        System.out.println("  » M pequeno economiza memória, mas o grafo fica mal conectado e o recall cai; M grande custa memória e construção.");
    }

    static void scenario6_quantization() {
        title("Cenário 6 — Quantização int8: 4× menos memória, e o que isso custa no recall");
        ScalarQuantizer sq = new ScalarQuantizer(base);
        System.out.printf("  float32: %s · int8: %s%n", mb((long) N * DIM * 4), mb(sq.bytes()));
        double r1 = 0, r2 = 0, r3 = 0;
        for (int i = 0; i < Q; i++) {
            r1 += Vectors.recall(sq.search(base, queries[i], K, K), truth[i]);
            r2 += Vectors.recall(sq.search(base, queries[i], K, 30), truth[i]);
            r3 += Vectors.recall(sq.search(base, queries[i], K, 100), truth[i]);
        }
        System.out.printf("  força bruta só com os códigos int8:           recall@10 = %.1f%%%n", 100 * r1 / Q);
        System.out.printf("  int8 para 30 candidatos + rerank em float32:   recall@10 = %.1f%%%n", 100 * r2 / Q);
        System.out.printf("  int8 para 100 candidatos + rerank em float32:  recall@10 = %.1f%%%n", 100 * r3 / Q);
        System.out.println("  » O erro de cada distância é pequeno, mas troca a ordem de vizinhos quase empatados.");
        System.out.println("  » O padrão de produção: códigos compactos na memória para achar candidatos, vetores completos (em disco) para reordenar poucos.");
    }

    static void scenario7_filters(Hnsw h) {
        title("Cenário 7 — Filtro por metadado: \"parecidos com isto, mas só da categoria X\"");
        Random rnd = new Random(7);
        int[] tag = new int[N];
        for (int i = 0; i < N; i++) tag[i] = rnd.nextInt(100);   // atributo independente do vetor
        System.out.printf("  %-38s %8s %12s %20s%n", "", "filtro", "recall@10", "distâncias/consulta");
        for (int pct : new int[]{50, 10, 1}) {
            IntPredicate ok = i -> tag[i] < pct;
            BruteForce bf = new BruteForce();
            int[][] t = new int[Q][];
            for (int i = 0; i < Q; i++) t[i] = bf.search(base, queries[i], K, ok);
            long bfCost = bf.comparisons / Q;
            double post = 0, postBig = 0, during = 0, returned = 0;
            long cPost = 0, cBig = 0, cDuring = 0;
            int bigEf = Math.min(2_000, 64 * 100 / pct);
            for (int i = 0; i < Q; i++) {
                h.distances = 0;
                int[] r = h.search(queries[i], 64, 64, null);
                int[] f = Arrays.stream(r).filter(ok::test).limit(K).toArray();
                cPost += h.distances;
                returned += f.length;
                post += Vectors.recall(f, t[i]);
                h.distances = 0;
                int[] rb = h.search(queries[i], bigEf, bigEf, null);
                cBig += h.distances;
                postBig += Vectors.recall(Arrays.stream(rb).filter(ok::test).limit(K).toArray(), t[i]);
                h.distances = 0;
                during += Vectors.recall(h.search(queries[i], K, 64, ok), t[i]);
                cDuring += h.distances;
            }
            System.out.printf("  %-38s %7d%% %11.1f%% %20s   (devolve %.1f de 10)%n", "pós-filtro (busca 64, filtra)", pct, 100 * post / Q, fmt(cPost / Q), returned / Q);
            System.out.printf("  %-38s %7d%% %11.1f%% %20s%n", "pós-filtro com ef = " + bigEf, pct, 100 * postBig / Q, fmt(cBig / Q));
            System.out.printf("  %-38s %7d%% %11.1f%% %20s%n", "filtro durante a travessia (ef 64)", pct, 100 * during / Q, fmt(cDuring / Q));
            System.out.printf("  %-38s %7d%% %11.1f%% %20s%n", "pré-filtro + força bruta", pct, 100.0, fmt(bfCost));
        }
        System.out.println("  » Com filtro de 1%, o pós-filtro devolve quase nada: dos 64 vizinhos, 0 ou 1 passam.");
        System.out.println("  » Filtrar durante a travessia anda por boa parte do grafo atrás de quem passa; com filtro seletivo, a força bruta no subconjunto sai mais barata e exata.");
        System.out.println("  » O ponto de virada depende de N: a força bruta no subconjunto custa filtro × N, que com 20 milhões de vetores e filtro de 10% seriam 2 milhões de distâncias.");
        System.out.println("  » Os planejadores de banco vetorial escolhem a estratégia pela seletividade estimada do filtro.");
    }

    static void scenario8_deletes(Hnsw h) {
        title("Cenário 8 — Deletar num grafo: tombstones");
        Random rnd = new Random(8);
        boolean[] deleted = new boolean[N];
        System.out.printf("  %10s %12s %22s%n", "deletados", "recall@10", "distâncias/consulta");
        int removed = 0;
        for (int pct : new int[]{0, 10, 30, 60}) {
            while (removed < N * pct / 100) {
                int i = rnd.nextInt(N);
                if (!deleted[i]) { deleted[i] = true; removed++; }
            }
            IntPredicate alive = i -> !deleted[i];
            BruteForce bf = new BruteForce();
            double rec = 0;
            h.distances = 0;
            for (int i = 0; i < Q; i++) {
                int[] t = bf.search(base, queries[i], K, alive);
                rec += Vectors.recall(h.search(queries[i], K, 64, alive), t);
            }
            System.out.printf("  %9d%% %11.1f%% %22s%n", pct, 100 * rec / Q, fmt(h.distances / Q));
        }
        System.out.println("  » Remover um nó de verdade desconectaria partes do grafo; por isso o nó vira tombstone: continua como caminho, some do resultado.");
        System.out.println("  » O recall até sobe um pouco: com menos vivos, os 10 vizinhos verdadeiros têm menos concorrentes perto deles.");
        System.out.println("  » Com muitos tombstones, cada consulta trabalha mais para achar 10 vivos. A saída é reconstruir o índice (ou os segmentos) de tempos em tempos.");
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String mb(long bytes) {
        if (bytes >= 1L << 30) return String.format("%.1f GB", bytes / (double) (1L << 30));
        return String.format("%.1f MB", bytes / 1048576.0);
    }
}
