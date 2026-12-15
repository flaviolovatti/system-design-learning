package systemdesign.observability.logs;

import static systemdesign.common.Console.title;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Demo do pipeline de logs em 8 cenários.
 * Acompanhe a saída junto com docs/observability/72-log-pipeline.html.
 */
public class LogsDemo {

    static final int BASE = 2_000, INCIDENT = 20_000, CAPACITY = 6_000, START = 300, END = 600, HORIZON = 1_800;
    static final long MEM_BUFFER = 50_000;
    static final int N = 200_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        List<LogGen.Event> events = sample(N, 72);
        double avgBytes = avgBytes(events);
        scenario1_volume(avgBytes);
        Pipeline.Result[] pr = scenario2_buffer();
        scenario3_parsing(events);
        scenario4_masking(events);
        double[] ratios = scenario5_storage(events);
        scenario6_cardinality(events);
        scenario7_cost(avgBytes, ratios);
        scenario8_audit(pr);
    }

    static List<LogGen.Event> sample(int n, long seed) {
        LogGen g = new LogGen(seed);
        List<LogGen.Event> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(g.next(1_700_000_000L + i / BASE, (i / 20_000) % 10 == 7));
        return out;
    }

    static double avgBytes(List<LogGen.Event> ev) {
        long b = 0;
        for (LogGen.Event e : ev) b += e.json().getBytes(StandardCharsets.UTF_8).length + 1;
        return (double) b / ev.size();
    }

    static void scenario1_volume(double avg) {
        title("Cenário 1 — Volume: 20 serviços, 2.000 linhas/s, e um incidente de 5 min a 10×");
        double gbDay = BASE * 86_400.0 * avg / 1e9;
        long normal5 = BASE * 300L, inc5 = INCIDENT * 300L;
        System.out.printf("  linha JSON média: %.0f bytes · %s linhas/dia · %.1f GB/dia%n", avg, fmt(BASE * 86_400L), gbDay);
        System.out.printf("  5 min normais: %s linhas, %s ERROR (3%%)%n", fmt(normal5), fmt((long) (normal5 * Pipeline.NORMAL[3])));
        System.out.printf("  5 min de incidente: %s linhas, %s ERROR (20%%) → %.0f× mais linhas e %.0f× mais ERROR%n",
                fmt(inc5), fmt((long) (inc5 * Pipeline.INCIDENT[3])), (double) inc5 / normal5, inc5 * Pipeline.INCIDENT[3] / (normal5 * Pipeline.NORMAL[3]));
        System.out.printf("  esses 5 min viram %.1f GB, %.0f%% de um dia normal inteiro%n", inc5 * avg / 1e9, 100.0 * inc5 / (BASE * 86_400.0));
        System.out.println("  » O pico de logs chega justamente quando eles mais importam: durante o incidente.");
    }

    static Pipeline.Result[] scenario2_buffer() {
        title("Cenário 2 — O agente no pico: buffer em memória × disco × backpressure × amostragem");
        System.out.printf("  premissas: envio de até %s linhas/s; pico de %s/s entre %d e %d s; buffer em memória de %s linhas%n",
                fmt(CAPACITY), fmt(INCIDENT), START, END, fmt(MEM_BUFFER));
        Pipeline pl = new Pipeline(BASE, INCIDENT, CAPACITY, START, END, HORIZON, MEM_BUFFER);
        Pipeline.Policy[] ps = Pipeline.Policy.values();
        Pipeline.Result[] rs = new Pipeline.Result[ps.length];
        System.out.printf("  %-14s %12s %12s %10s %12s %12s %14s%n", "", "perdidas", "ERROR perd.", "auditoria", "atraso máx", "app travada", "buffer zera em");
        for (int i = 0; i < ps.length; i++) {
            Pipeline.Result r = rs[i] = pl.run(ps[i]);
            String app = ps[i] == Pipeline.Policy.BACKPRESSURE ? r.blockedSeconds + " s" : "—";
            System.out.printf("  %-14s %12s %12s %10s %10.0f s %12s %12d s%n", name(ps[i]), fmt(r.lost), fmt(r.lostError), fmt(r.lostAudit),
                    r.maxDelaySec, app, r.drainedAt);
        }
        Pipeline.Result bp = rs[2];
        System.out.printf("  backpressure: pico de %s linhas presas na aplicação; a última espera %.0f s para ser escrita%n", fmt(bp.blockedLines), bp.maxAppWaitSec);
        Pipeline.Result sm = rs[3];
        System.out.printf("  amostragem: descartou %s de DEBUG/INFO, %s de WARN, %s de ERROR e %s de auditoria (%d s descartando)%n",
                fmt(sm.lostDebugInfo), fmt(sm.lostWarn), fmt(sm.lostError), fmt(sm.lostAudit), sm.sampledSeconds);
        Pipeline.Result mm = rs[0];
        System.out.printf("  memória, para comparar: %s de DEBUG/INFO, %s de WARN, %s de ERROR%n", fmt(mm.lostDebugInfo), fmt(mm.lostWarn), fmt(mm.lostError));
        System.out.println("  » Memória perde sem escolher; disco segura mas atrasa; backpressure trava o usuário; amostrar escolhe o que perder.");
        return rs;
    }

    static void scenario3_parsing(List<LogGen.Event> ev) {
        title("Cenário 3 — Texto livre com regex × log estruturado (200 mil eventos)");
        List<String> text = Parsing.textLines(ev, new java.util.Random(3));
        Parsing.Stats t = Parsing.parseText(text);
        Parsing.Stats j = Parsing.parseJson(ev);
        System.out.printf("  texto: %s linhas para %s eventos; %s não casam com o regex (%.1f%%), %s delas são pedaços de stack trace%n",
                fmt(t.lines()), fmt(ev.size()), fmt(t.unparsed()), 100.0 * t.unparsed() / t.lines(), fmt(t.orphanStackLines()));
        System.out.printf("  e %s são do serviço pagamentos depois que ele mudou o formato%n", fmt(t.unparsed() - t.orphanStackLines()));
        System.out.printf("  JSON: %s eventos, %s não parseados (a stack trace vai dentro do campo msg)%n", fmt(j.lines()), fmt(j.unparsed()));
        System.out.println("  » Uma linha não parseada não entra nos filtros por nível nem por serviço: some das buscas e dos alertas.");
    }

    static void scenario4_masking(List<LogGen.Event> ev) {
        title("Cenário 4 — Dados sensíveis: mascarar no processamento");
        List<String> raw = new ArrayList<>(), masked = new ArrayList<>();
        int withPii = 0;
        for (LogGen.Event e : ev) { String j = e.json(); raw.add(j); masked.add(Parsing.mask(j)); if (e.hasPii()) withPii++; }
        System.out.printf("  eventos com e-mail de cliente: %s · guardados sem máscara: %s linhas com e-mail visível · com máscara: %s%n",
                fmt(withPii), fmt(Parsing.leaked(raw)), fmt(Parsing.leaked(masked)));
        System.out.println("  » Mascarar antes de indexar. Depois de indexado, o dado sensível está no índice, nas réplicas e nos backups.");
    }

    /** Premissa (não é medição): vazão de descomprimir + procurar texto, por núcleo. */
    static final int SCAN_MB_PER_S = 500;
    static double scanMs(long bytes) { return bytes / (SCAN_MB_PER_S * 1e6) * 1000; }

    static double[] scenario5_storage(List<LogGen.Event> ev) {
        title("Cenário 5 — Indexar tudo × só rótulos com blocos comprimidos (200 mil eventos)");
        Storage.FullIndex fi = new Storage.FullIndex();
        Storage.LabelStore ls = new Storage.LabelStore(e -> e.service() + "|" + e.level());
        for (LogGen.Event e : ev) { fi.add(e); ls.add(e); }
        ls.flushAll();
        long fiTotal = fi.rawBytes + fi.indexBytes(), lsTotal = ls.compressedBytes + ls.indexBytes();
        System.out.printf("  logs crus: %s%n", mb(fi.rawBytes));
        System.out.printf("  índice completo: documentos %s + índice %s (%s termos) = %s (%.2f× o cru)%n",
                mb(fi.rawBytes), mb(fi.indexBytes()), fmt(fi.postings.size()), mb(fiTotal), (double) fiTotal / fi.rawBytes);
        System.out.printf("  só rótulos: %d streams, %d blocos, %s comprimidos + índice %s = %s (%.2f× o cru)%n",
                ls.streams(), ls.chunkCount, mb(ls.compressedBytes), kb(ls.indexBytes()), mb(lsTotal), (double) lsTotal / ls.rawBytes);

        long[] a = fi.and("service:pagamentos", "level:ERROR", "msg:timeout");
        long[] b = ls.grep(k -> k.equals("pagamentos|ERROR"), "timeout");
        System.out.println("  consulta A: pagamentos, ERROR, contendo \"timeout\"");
        System.out.printf("    índice completo: %s achadas lendo %s postings%n", fmt(a[0]), fmt(a[1]));
        System.out.printf("    só rótulos: %s achadas varrendo %s linhas de 1 stream (%s descomprimidos, ~%.2f ms no modelo)%n", fmt(b[0]), fmt(b[1]), kb(b[2]), scanMs(b[2]));

        String trace = ev.get(123_456).traceId();
        long[] c = fi.and("trace_id:" + trace);
        long[] d = ls.grep(k -> true, trace);
        System.out.println("  consulta B: todas as linhas de um trace_id (não é rótulo)");
        System.out.printf("    índice completo: %s achada lendo %s posting%n", fmt(c[0]), fmt(c[1]));
        System.out.printf("    só rótulos: %s achada varrendo %s linhas de todos os %d streams (%s descomprimidos, ~%.0f ms no modelo)%n",
                fmt(d[0]), fmt(d[1]), ls.streams(), mb(d[2]), scanMs(d[2]));
        System.out.printf("    (premissa do modelo: varredura a %d MB/s por núcleo, entre descomprimir e procurar o texto; no índice, o custo é ler as postings)%n", SCAN_MB_PER_S);
        System.out.println("  » Indexar tudo paga em disco para toda busca ser rápida; indexar só rótulos paga em CPU nas buscas que fogem dos rótulos.");
        return new double[]{(double) fiTotal / fi.rawBytes, (double) lsTotal / ls.rawBytes};
    }

    static void scenario6_cardinality(List<LogGen.Event> ev) {
        title("Cenário 6 — Cardinalidade: o que vira rótulo");
        System.out.printf("  %-30s %10s %10s %14s %14s%n", "rótulos", "streams", "blocos", "linhas/bloco", "comprimido");
        List<java.util.function.Function<LogGen.Event, String>> fs = List.of(
                e -> e.service() + "|" + e.level(),
                e -> e.service() + "|" + e.level() + "|" + (e.traceId().hashCode() & 63),
                e -> e.service() + "|" + e.level() + "|" + e.traceId());
        String[] names = {"service, level", "+ shard (64 valores)", "+ trace_id"};
        for (int i = 0; i < fs.size(); i++) {
            Storage.LabelStore ls = new Storage.LabelStore(fs.get(i));
            for (LogGen.Event e : ev) ls.add(e);
            ls.flushAll();
            System.out.printf("  %-30s %10s %10s %14.1f %14s%n", names[i], fmt(ls.streams()), fmt(ls.chunkCount), (double) ev.size() / ls.chunkCount,
                    mb(ls.compressedBytes + ls.indexBytes()));
        }
        System.out.println("  » trace_id como rótulo cria um stream por requisição: blocos de 1 linha, que quase não comprimem, e um índice do tamanho dos dados.");
        System.out.println("    trace_id é campo do conteúdo (buscado por varredura ou por um índice separado), não rótulo.");
    }

    static void scenario7_cost(double avg, double[] ratios) {
        title("Cenário 7 — Retenção e custo (modelo com premissas declaradas)");
        double gbDay = BASE * 86_400.0 * avg / 1e9;
        double hot = 1.00, cold = 0.10;   // custo relativo por GB-mês: SSD indexado com 1 réplica extra = 1,00 por cópia; object storage = 0,10
        System.out.printf("  premissas: %.1f GB/dia crus; custo relativo por GB-mês: disco quente 1,00 por cópia (2 cópias), object storage 0,10%n", gbDay);
        System.out.printf("  fatores medidos no cenário 5: índice completo %.2f× o cru, rótulos + blocos %.2f× o cru%n", ratios[0], ratios[1]);
        double a = gbDay * 30 * ratios[0] * 2, aCost = a * hot;
        double b = gbDay * 30 * ratios[1], bCost = b * cold;
        double c1 = gbDay * 7 * ratios[0] * 2, c2 = gbDay * 90 * ratios[1], cCost = c1 * hot + c2 * cold;
        System.out.printf("  %-44s %12s %14s%n", "", "guardado", "custo relativo");
        System.out.printf("  %-44s %10.0f GB %14.0f%n", "tudo indexado por 30 dias", a, aCost);
        System.out.printf("  %-44s %10.0f GB %14.0f%n", "só rótulos em object storage por 30 dias", b, bCost);
        System.out.printf("  %-44s %10.0f GB %14.0f%n", "7 dias indexado + 90 dias frio (rótulos)", c1 + c2, cCost);
        System.out.printf("  » 3× mais dias de histórico por %.0f%% do custo de indexar tudo por 30 dias.%n", 100 * cCost / aCost);
    }

    static void scenario8_audit(Pipeline.Result[] rs) {
        title("Cenário 8 — Auditoria: logs que não podem ser amostrados");
        Pipeline.Result mem = rs[0], sm = rs[3];
        long naive = sm.naiveAuditLost;
        System.out.printf("  buffer em memória estourando: %s registros de auditoria perdidos%n", fmt(mem.lostAudit));
        System.out.printf("  amostragem que trata auditoria como INFO comum: %s perdidos%n", fmt(naive));
        System.out.printf("  amostragem que nunca descarta auditoria: %s perdidos%n", fmt(sm.lostAudit));
        System.out.println("  » Auditoria vai por um caminho próprio: fila durável, sem amostragem, com retenção definida por regra, não por custo.");
    }

    static String name(Pipeline.Policy p) {
        return switch (p) { case MEMORY -> "memória"; case DISK -> "disco"; case BACKPRESSURE -> "backpressure"; case SAMPLING -> "amostragem"; };
    }

    static String fmt(long v) { return String.format("%,d", v); }
    static String mb(long b) { return String.format("%.1f MB", b / 1e6); }
    static String kb(long b) { return String.format("%.1f KB", b / 1e3); }
}
