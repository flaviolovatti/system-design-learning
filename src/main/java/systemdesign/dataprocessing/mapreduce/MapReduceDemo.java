package systemdesign.dataprocessing.mapreduce;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Demo de MapReduce em 8 cenários.
 * Acompanhe a saída junto com docs/dataprocessing/43-mapreduce.html.
 *
 * Os dados e as três fases são de verdade (1 milhão de linhas de log processadas aqui); o tempo
 * de cada tarefa é calculado pelo {@link Cluster} com premissas declaradas (disco, rede, CPU).
 */
public class MapReduceDemo {

    static final int LINES = 1_000_000, SPLITS = 32, WORKERS = 8, SLOTS = 2, PAGES = 20_000, USERS = 200_000;
    static List<LogData.Split> data;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        data = LogData.generate(LINES, LINES / SPLITS, PAGES, 1.1, USERS, WORKERS, 43);
        scenario1_phases();
        scenario2_combiner();
        scenario3_hotKey();
        scenario4_workerFailure();
        scenario5_stragglers();
        scenario6_locality();
        scenario7_join();
        scenario8_iterative();
    }

    /** As três fases num exemplo de 6 linhas, e depois o job inteiro. */
    static void scenario1_phases() {
        title("Cenário 1 — Map → shuffle → reduce: visitas por página");
        List<LogData.Split> tiny = List.of(
                new LogData.Split(0, List.of("10:00:01 GET /p/1 u7 200", "10:00:02 GET /p/2 u3 200", "10:00:03 GET /p/1 u9 200"), new int[]{0}, 0),
                new LogData.Split(1, List.of("10:00:04 GET /p/3 u7 200", "10:00:05 GET /p/1 u2 200", "10:00:06 GET /p/2 u7 200"), new int[]{1}, 0));
        for (LogData.Split s : tiny) {
            Engine.MapOutput m = Engine.map(s, Engine::visitsMapper, null, 2);
            System.out.printf("  map %d: %s%n", s.id(), describe(m));
        }
        Engine.JobData tinyJob = Engine.run(tiny, Engine::visitsMapper, null, Engine::sumAll, 2);
        System.out.println("  reduce: cada reducer junta o seu balde de todos os maps, ordena e soma → " + tinyJob.output());
        System.out.println();

        Engine.JobData job = Engine.run(data, Engine::visitsMapper, null, Engine::sumAll, 8);
        Cluster c = new Cluster(WORKERS, SLOTS);
        Cluster.Result mp = c.run(Cluster.mapTasks(data), Cluster.Options.plain());
        Cluster.Result rd = c.run(Cluster.reduceTasks(job.reducerRecords(), job.reducerBytes()), Cluster.Options.plain());
        long inBytes = data.stream().mapToLong(LogData.Split::bytes).sum();
        System.out.printf("  entrada: %s linhas, %s em %d splits · cluster de %d máquinas × %d slots · 8 reducers%n",
                fmt(LINES), mb(inBytes), SPLITS, WORKERS, SLOTS);
        System.out.printf("  shuffle: %s pares (%s) · %s páginas distintas na saída%n", fmt(job.shuffleRecords()), mb(job.shuffleBytes()), fmt(job.output().size()));
        System.out.printf("  tempo: map %s + reduce %s = %s%n", sec(mp.makespanMs()), sec(rd.makespanMs()), sec(mp.makespanMs() + rd.makespanMs()));
        System.out.print("  páginas mais visitadas:");
        job.output().entrySet().stream().sorted((a, b) -> Long.compare(Long.parseLong(b.getValue()), Long.parseLong(a.getValue()))).limit(5)
                .forEach(e -> System.out.printf(" %s=%s", e.getKey(), fmt(Long.parseLong(e.getValue()))));
        System.out.println();
        System.out.println("  » Ninguém escreveu código distribuído: só map (linha → par) e reduce (lista → total). O resto é o framework.");
    }

    /** Combiner: somar dentro do map antes de mandar pela rede. */
    static void scenario2_combiner() {
        title("Cenário 2 — Combiner: somar no map antes do shuffle");
        Cluster c = new Cluster(WORKERS, SLOTS);
        double mapMs = c.run(Cluster.mapTasks(data), Cluster.Options.plain()).makespanMs();
        System.out.printf("  %-16s %16s %14s %14s %12s%n", "", "pares no shuffle", "bytes", "reduce", "total");
        Map<String, String> ref = null;
        for (boolean combine : new boolean[]{false, true}) {
            Engine.JobData job = Engine.run(data, Engine::visitsMapper, combine ? Engine::sum : null, Engine::sumAll, 8);
            double rd = c.run(Cluster.reduceTasks(job.reducerRecords(), job.reducerBytes()), Cluster.Options.plain()).makespanMs();
            System.out.printf("  %-16s %16s %14s %14s %12s%n", combine ? "com combiner" : "sem combiner", fmt(job.shuffleRecords()), mb(job.shuffleBytes()), sec(rd), sec(mapMs + rd));
            if (ref == null) ref = job.output(); else System.out.println("  saída igual nos dois: " + ref.equals(job.output()));
        }
        System.out.println("  » Funciona porque a soma é associativa e comutativa. Média não é: combine (soma, contagem) e divida no reduce.");
    }

    /** Chave quente: um reducer recebe muito mais que os outros, e o job espera por ele. */
    static void scenario3_hotKey() {
        title("Cenário 3 — Chave quente: usuários distintos por página, 16 reducers (uma onda nos 16 slots)");
        Cluster c = new Cluster(WORKERS, SLOTS);
        int R = 16;
        Engine.JobData job = Engine.run(data, Engine::pageUserMapper, null, Engine::countDistinct, R);
        long max = 0, sum = 0;
        int hot = 0;
        for (int r = 0; r < R; r++) {
            sum += job.reducerRecords()[r];
            if (job.reducerRecords()[r] > max) { max = job.reducerRecords()[r]; hot = r; }
        }
        Cluster.Result rd = c.run(Cluster.reduceTasks(job.reducerRecords(), job.reducerBytes()), Cluster.Options.plain());
        long top = job.maps().stream().flatMap(m -> m.buckets().stream()).flatMap(List::stream).filter(p -> p.key().equals("/p/1")).count();
        System.out.printf("  /p/1 sozinha tem %s das %s visitas (%.1f%%)%n", fmt(top), fmt(LINES), 100.0 * top / LINES);
        System.out.printf("  sem sal: reducer %d recebe %s registros; a média é %s (%.1fx) · reduce leva %s%n",
                hot, fmt(max), fmt(sum / R), (double) max / (sum / (double) R), sec(rd.makespanMs()));
        double[] fin = rd.finishMs().clone();
        java.util.Arrays.sort(fin);
        System.out.printf("  %d reducers terminam até %s; o último, em %s%n", R - 1, sec(fin[R - 2]), sec(fin[R - 1]));

        int salts = 16;
        Engine.JobData stage1 = Engine.run(data, line -> {
            String u = LogData.user(line);
            return List.of(new Engine.Pair(LogData.page(line) + "#" + Math.floorMod(u.hashCode(), salts), u));
        }, null, Engine::countDistinct, R);
        List<LogData.Split> stage1Out = toSplits(stage1.output());
        Engine.JobData stage2 = Engine.run(stage1Out, line -> {
            String[] kv = line.split("\t");
            return List.of(new Engine.Pair(kv[0].substring(0, kv[0].indexOf('#')), kv[1]));
        }, Engine::sum, Engine::sumAll, R);
        long max1 = 0, sum1 = 0;
        for (long r : stage1.reducerRecords()) { max1 = Math.max(max1, r); sum1 += r; }
        double t1 = c.run(Cluster.reduceTasks(stage1.reducerRecords(), stage1.reducerBytes()), Cluster.Options.plain()).makespanMs();
        double t2map = c.run(Cluster.mapTasks(stage1Out), Cluster.Options.plain()).makespanMs();
        double t2 = c.run(Cluster.reduceTasks(stage2.reducerRecords(), stage2.reducerBytes()), Cluster.Options.plain()).makespanMs();
        System.out.printf("  com sal (chave = página#(hash(usuário) mod %d)): maior reducer %s, média %s (%.2fx) · reduce leva %s%n",
                salts, fmt(max1), fmt(sum1 / R), (double) max1 / (sum1 / (double) R), sec(t1));
        System.out.printf("  2ª etapa (somar os %d pedaços de cada página): map %s + reduce %s%n", salts, sec(t2map), sec(t2));
        System.out.printf("  reduce sem sal %s × com sal %s + 2ª etapa %s = %s%n", sec(rd.makespanMs()), sec(t1), sec(t2map + t2), sec(t1 + t2map + t2));
        double big0 = c.run(Cluster.reduceTasks(times(job.reducerRecords(), 10), times(job.reducerBytes(), 10)), Cluster.Options.plain()).makespanMs();
        double big1 = c.run(Cluster.reduceTasks(times(stage1.reducerRecords(), 10), times(stage1.reducerBytes(), 10)), Cluster.Options.plain()).makespanMs();
        System.out.printf("  estimativa com 10x os dados (tarefas 10x maiores, 2ª etapa igual): sem sal %s × com sal %s%n",
                sec(big0), sec(big1 + t2map + t2));
        System.out.println("  resultado igual ao sem sal: " + job.output().equals(stage2.output()));
        System.out.println("  » O sal pelo usuário mantém a contagem exata: o mesmo usuário cai sempre no mesmo pedaço, então somar os pedaços não conta ninguém duas vezes.");
        System.out.println("  » O atraso do reducer quente cresce com os dados; a etapa extra custa quase o mesmo. Com poucos dados, o sal quase empata.");
    }

    /** Máquina cai no meio do map: só as tarefas dela são refeitas. E a saída precisa ser atômica. */
    static void scenario4_workerFailure() {
        title("Cenário 4 — Uma máquina cai no meio da fase de map");
        Cluster c = new Cluster(WORKERS, SLOTS);
        List<Cluster.Task> maps = Cluster.mapTasks(data);
        Cluster.Result ok = c.run(maps, Cluster.Options.plain());
        double at = ok.makespanMs() * 0.75;
        Cluster.Result lostAll = c.run(maps, new Cluster.Options(true, 3, at, true, false));
        Cluster.Result keepOut = c.run(maps, new Cluster.Options(true, 3, at, false, false));
        System.out.printf("  sem falha: map em %s · máquina 3 cai em t=%s%n", sec(ok.makespanMs()), sec(at));
        System.out.printf("  %-48s %8s %10s %12s%n", "", "refeitas", "map", "desperdício");
        System.out.printf("  %-48s %8d %10s %12s%n", "saída do map no disco da máquina (MapReduce)", lostAll.reruns(), sec(lostAll.makespanMs()), sec(lostAll.wastedMs()));
        System.out.printf("  %-48s %8d %10s %12s%n", "saída guardada fora dela (shuffle service)", keepOut.reruns(), sec(keepOut.makespanMs()), sec(keepOut.wastedMs()));
        System.out.println("  » Cada tarefa é determinística e só lê a sua entrada: refazer é só rodar de novo em outra máquina, sem coordenar nada.");

        // escrita do resultado: duas tentativas do mesmo reducer (a original travou e uma nova foi lançada)
        List<String> part = List.of("/p/1\t31207", "/p/2\t15891", "/p/3\t10233");
        List<String> direct = new ArrayList<>(), renamed = new ArrayList<>();
        Set<String> committed = new HashSet<>();
        for (int attempt = 1; attempt <= 2; attempt++) {
            List<String> written = attempt == 1 ? part.subList(0, 2) : part;   // a 1ª tentativa escreveu metade e travou
            direct.addAll(written);
            List<String> tmp = new ArrayList<>(written);                       // _temporary/attempt_N/part-00005
            if (attempt == 2 && committed.add("part-00005")) renamed.addAll(tmp);   // rename atômico: só uma tentativa vence
        }
        System.out.printf("  saída escrita direto no arquivo final: %d linhas para 3 páginas (%d duplicadas)%n", direct.size(), direct.size() - 3);
        System.out.printf("  escrita num diretório temporário + rename no fim: %d linhas, 0 duplicadas%n", renamed.size());
    }

    /** Uma máquina lenta segura o job inteiro; cópias especulativas resolvem. */
    static void scenario5_stragglers() {
        title("Cenário 5 — Straggler: a máquina 7 está 5x mais lenta");
        System.out.printf("  %-34s %10s %10s %10s %8s %14s%n", "", "map", "reduce", "total", "cópias", "venceram");
        Engine.JobData job = Engine.run(data, Engine::visitsMapper, Engine::sum, Engine::sumAll, 16);
        for (int mode = 0; mode < 3; mode++) {
            Cluster c = new Cluster(WORKERS, SLOTS);
            if (mode > 0) c.slowdown[7] = 5;
            Cluster.Options o = new Cluster.Options(true, -1, 0, false, mode == 2);
            Cluster.Result mp = c.run(Cluster.mapTasks(data), o);
            Cluster.Result rd = c.run(Cluster.reduceTasks(job.reducerRecords(), job.reducerBytes()), o);
            String label = mode == 0 ? "todas normais" : mode == 1 ? "máquina 7 lenta, sem especulação" : "máquina 7 lenta, com especulação";
            System.out.printf("  %-34s %10s %10s %10s %8d %14d%n", label, sec(mp.makespanMs()), sec(rd.makespanMs()),
                    sec(mp.makespanMs() + rd.makespanMs()), mp.backups() + rd.backups(), mp.backupWins() + rd.backupWins());
        }
        System.out.println("  » Quando a fila acaba, os slots livres rodam cópias das tarefas mais atrasadas; vale a que terminar primeiro.");
        System.out.println("    Só é seguro porque as tarefas são determinísticas e a saída é atômica (cenário 4).");
    }

    /** Levar o código até os dados: ler do disco local em vez de pela rede. */
    static void scenario6_locality() {
        title("Cenário 6 — Localidade: levar o código até os dados");
        Cluster c = new Cluster(WORKERS, SLOTS);
        System.out.printf("  %-34s %8s %8s %14s %10s%n", "", "locais", "remotas", "pela rede", "map");
        for (boolean pref : new boolean[]{true, false}) {
            Cluster.Result r = c.run(Cluster.mapTasks(data), new Cluster.Options(pref, -1, 0, false, false));
            System.out.printf("  %-34s %8d %8d %14s %10s%n", pref ? "agenda onde está uma das 3 cópias" : "agenda na primeira máquina livre",
                    r.localTasks(), r.remoteTasks(), mb(r.networkBytes()), sec(r.makespanMs()));
        }
        System.out.println("  » Os dados são grandes e o código é pequeno: mandar o jar para a máquina que tem o bloco é mais barato que o contrário.");
        System.out.println("  » No modelo, cada tarefa tem 50 MB/s de rede só para ela. Num cluster real o link é dividido entre todas as tarefas");
        System.out.println("    que leem ao mesmo tempo, então os 24,7 MB de leituras remotas pesam mais do que estes 30 ms.");
    }

    /** Join: juntar visitas com o cadastro de páginas. */
    static void scenario7_join() {
        title("Cenário 7 — Join: visitas × cadastro de páginas (categoria de cada página)");
        Map<String, String> category = new HashMap<>();
        long tableBytes = 0;
        String[] cats = {"esportes", "política", "tecnologia", "cultura", "economia"};
        for (int p = 1; p <= PAGES; p++) {
            String k = "/p/" + p, v = cats[p % cats.length];
            category.put(k, v);
            tableBytes += k.length() + v.length() + 2;
        }
        long visitBytes = 0, visitPairBytes = 0;
        Map<String, Long> broadcast = new HashMap<>();
        for (LogData.Split s : data) {
            for (String line : s.lines()) {
                String page = LogData.page(line);
                visitBytes += line.length() + page.length() + 2;         // reduce-side: a linha inteira viaja com a chave
                visitPairBytes += page.length() + 3;
                broadcast.merge(category.get(page), 1L, Long::sum);      // map-side: consulta a tabela na memória
            }
        }
        long reduceShuffle = visitBytes + tableBytes;
        long broadcastShip = tableBytes * WORKERS;                       // uma cópia por máquina, compartilhada pelos slots
        System.out.printf("  visitas: %s linhas · cadastro: %s páginas (%s)%n", fmt(LINES), fmt(PAGES), kb(tableBytes));
        System.out.printf("  reduce-side join: as visitas (linha inteira) e o cadastro vão para o shuffle por página → %s pela rede%n", mb(reduceShuffle));
        System.out.printf("  broadcast join: o cadastro vai inteiro para cada uma das %d máquinas → %s pela rede (%.0fx menos), sem shuffle das visitas%n",
                WORKERS, mb(broadcastShip), (double) reduceShuffle / broadcastShip);
        System.out.printf("  visitas por categoria (iguais nos dois): %s%n", new java.util.TreeMap<>(broadcast));
        long bigTable = visitBytes;                                      // se o "cadastro" fosse do tamanho das visitas
        System.out.printf("  se a tabela menor tivesse %s, o broadcast mandaria %s (%.1fx o reduce-side, %s) e ela teria que caber na memória de cada máquina%n",
                mb(bigTable), mb(bigTable * WORKERS), (double) bigTable * WORKERS / (visitBytes + bigTable), mb(visitBytes + bigTable));
        System.out.println("  » Broadcast é para juntar uma tabela grande com uma pequena. Duas grandes: reduce-side (ou ambas já particionadas pela chave).");
    }

    /** Por que o Spark: jobs iterativos relendo e regravando tudo no disco a cada passo. */
    static void scenario8_iterative() {
        title("Cenário 8 — 10 iterações (estilo PageRank): MapReduce × dados em memória (modelo)");
        long d = data.stream().mapToLong(LogData.Split::bytes).sum();
        int it = 10;
        long mrDisk = it * (d + 3 * d);                                  // lê do HDFS e grava 3 cópias a cada iteração
        long sparkDisk = d;                                              // lê uma vez; o resto fica em memória
        double mrSec = it * ((d + 3 * d) / (Cluster.DISK_MB_S * 1e6) / WORKERS + 2 * Cluster.STARTUP_MS / 1000 * 3);
        double sparkSec = d / (Cluster.DISK_MB_S * 1e6) / WORKERS + it * 0.02;
        System.out.printf("  dados: %s · MapReduce encadeado: %s lidos e gravados em disco · em memória: %s%n", mb(d), mb(mrDisk), mb(sparkDisk));
        System.out.printf("  tempo de I/O e início de tarefas estimado: %.1f s × %.1f s%n", mrSec, sparkSec);
        System.out.println("  » Cada job MapReduce começa e termina no sistema de arquivos. O Spark guarda o resultado intermediário em memória");
        System.out.println("    e planeja as etapas como um grafo (DAG): o disco só volta a ser usado no shuffle ou se faltar memória.");
    }

    // ---------- helpers ----------

    static String describe(Engine.MapOutput m) {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < m.buckets().size(); r++) {
            sb.append("balde ").append(r).append("=");
            sb.append(m.buckets().get(r).stream().map(p -> "(" + p.key() + "," + p.value() + ")").toList());
            if (r + 1 < m.buckets().size()) sb.append("  ");
        }
        return sb.toString();
    }

    static List<LogData.Split> toSplits(Map<String, String> kv) {
        List<String> lines = new ArrayList<>();
        kv.forEach((k, v) -> lines.add(k + "\t" + v));
        List<LogData.Split> out = new ArrayList<>();
        int per = (lines.size() + SPLITS - 1) / SPLITS;
        for (int i = 0; i < lines.size(); i += per) {
            List<String> part = lines.subList(i, Math.min(lines.size(), i + per));
            long b = part.stream().mapToLong(l -> l.length() + 1).sum();
            int id = out.size();
            out.add(new LogData.Split(id, part, new int[]{id % WORKERS, (id + 3) % WORKERS, (id + 6) % WORKERS}, b));
        }
        return out;
    }

    static long[] times(long[] a, int k) {
        long[] out = new long[a.length];
        for (int i = 0; i < a.length; i++) out[i] = a[i] * k;
        return out;
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String mb(long bytes) {
        if (bytes >= 1_000_000_000L) return String.format("%.2f GB", bytes / 1e9);
        return bytes >= 1_000_000 ? String.format("%.1f MB", bytes / 1e6) : String.format("%.1f KB", bytes / 1e3);
    }

    static String kb(long bytes) {
        return String.format("%.0f KB", bytes / 1e3);
    }

    static String sec(double ms) {
        return String.format("%.2f s", ms / 1000);
    }

}
