package systemdesign.casestudies.llmserving;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Exemplo 100 — servindo LLMs: batching contínuo e KV cache.
 *
 * <p>Tudo é modelado (sem GPU e sem modelo real): o custo de cada passo vem das premissas de {@link Model}, e as
 * cargas vêm de {@link Workload} com semente fixa. A saída é a mesma em toda execução.
 */
public final class LlmServingDemo {

    static final long SEED = 100;
    static final double INF = Double.POSITIVE_INFINITY;

    public static void main(String[] args) {
        premises();
        prefillVsDecode();
        batching();
        kvMemory();
        prefixCache();
        chunkedPrefill();
        routing();
    }

    static void premises() {
        title("Premissas do modelo (não são medições de hardware)");
        System.out.println("Modelo de 8 bi de parâmetros em 16 bits: 16 GB de pesos lidos a cada passo.");
        System.out.println("Banda de memória 2 TB/s → " + ms(Model.WEIGHTS_MS) + " por passo só de pesos; computação efetiva 300 TFLOP/s → "
                + num(Model.FLOP_MS_PER_TOKEN, 4) + " ms por token.");
        System.out.println("KV por token = 2 × 32 camadas × 8 cabeças KV × 128 dim × 2 bytes = " + num(Model.KV_BYTES_PER_TOKEN / 1024.0, 0) + " KiB.");
        System.out.println("Passo = max(pesos + KV lido, tokens × custo por token). Swap e transferência de KV: 25 GB/s.");
    }

    // ------------------------------------------------------------------ 1
    static void prefillVsDecode() {
        title("1. Prefill (limitado por computação) × decode (limitado por memória)");
        int p = 2000, o = 300;
        double prefill = Model.stepMs(p, 0);
        double decodeSum = 0;
        for (int i = 1; i < o; i++) decodeSum += Model.stepMs(1, p + i);
        System.out.printf("Uma requisição sozinha (prompt %d, saída %d): TTFT %s; cada token depois leva %s (TPOT);%n", p, o, ms(prefill), ms(decodeSum / (o - 1)));
        System.out.printf("total %s — %s no prefill e %s nos %d passos de decode.%n", ms(prefill + decodeSum), pct(prefill / (prefill + decodeSum)), pct(decodeSum / (prefill + decodeSum)), o - 1);
        System.out.printf("No prefill a GPU computa %s do tempo; num passo de decode com lote 1, %s.%n",
                pct(Model.computeMs(p) / prefill), pct(Model.computeMs(1) / Model.stepMs(1, p)));
        System.out.println();
        System.out.println("Decode com lote B, cada sequência com 500 tokens de contexto:");
        System.out.printf("%-6s %12s %14s %16s %14s%n", "lote", "passo", "tokens/s", "por sequência", "computação");
        for (int b : new int[] {1, 8, 32, 64, 128, 256, 512}) {
            double st = Model.stepMs(b, 500L * b);
            System.out.printf("%-6d %12s %14s %16s %14s%n", b, ms(st), num(b / st * 1000, 0), num(1000 / st, 1) + " tok/s", pct(Model.computeMs(b) / st));
        }
        System.out.println("Ler os 16 GB de pesos custa o mesmo para 1 ou 256 sequências: o lote divide esse custo.");
        System.out.println("O KV de cada sequência, não — com contexto longo, ele passa a dominar o passo.");
        double ctx4k = Model.stepMs(64, 4000L * 64);
        System.out.printf("Lote 64 com 4.000 tokens de contexto cada: passo de %s, %s do tempo lendo KV.%n", ms(ctx4k), pct(64 * 4000 * Model.KV_MS_PER_TOKEN / ctx4k));
    }

    // ------------------------------------------------------------------ 2
    static void batching() {
        title("2. Batching estático × dinâmico × contínuo");
        System.out.println("Chat avulso, chegadas Poisson por 300 s; prompt mediano 500, saída mediana 180 (cauda até 1.000). KV de 8 GiB.");
        System.out.println("estático: lote de 16, espera encher (ou 1 s); dinâmico: até 32, janela de 50 ms; ambos rodam o lote até a última terminar.");
        System.out.println("contínuo: até 64 sequências; entra e sai gente a cada passo.");
        System.out.printf("%-6s %-10s %12s %12s %12s %12s %14s %10s%n", "carga", "batching", "tokens/s", "TTFT p50", "TTFT p99", "fim p50", "lote médio", "GPU ocup.");
        for (double rate : new double[] {1.5, 6}) {
            for (Engine.Batching b : Engine.Batching.values()) {
                Engine.Cfg c = new Engine.Cfg();
                c.batching = b;
                c.batchSize = b == Engine.Batching.STATIC ? 16 : 32;
                List<Req> w = Workload.chat(SEED, rate, 300);
                Engine e = run(c, w);
                Stats s = new Stats(e.finished);
                System.out.printf("%-6s %-10s %12s %12s %12s %12s %14s %10s%n", num(rate, 1) + "/s", name(b), num(e.outTokens / s.span * 1000, 0),
                        sec(s.ttft(0.5)), sec(s.ttft(0.99)), sec(s.e2e(0.5)), num(e.occMs / e.busyMs, 1), pct(e.busyMs / s.span));
            }
        }
        System.out.println("No estático e no dinâmico, a sequência que gera 1.000 tokens segura o lote inteiro: as vagas de quem já");
        System.out.println("terminou ficam vazias, e quem chegou espera o lote acabar. O contínuo devolve a vaga no passo seguinte.");
    }

    // ------------------------------------------------------------------ 3
    static void kvMemory() {
        title("3. KV cache: reserva contígua × blocos paginados");
        System.out.println("KV de 4 GiB (2.048 blocos de 16 tokens = 32.768 tokens), max_len 4.096, até 256 sequências; chat a 10/s por 120 s.");
        System.out.printf("%-30s %10s %12s %12s %12s %12s %14s%n", "alocação", "em lote", "KV usado", "tokens/s", "TTFT p50", "TTFT p99", "preempções");
        String[] names = {"contígua pelo max_len", "paginada + recompute", "paginada + swap para a CPU"};
        Engine[] es = new Engine[3];
        for (int k = 0; k < 3; k++) {
            Engine.Cfg c = new Engine.Cfg();
            c.kvBlocks = 2048;
            c.maxSeqs = 256;
            c.contiguous = k == 0;
            c.preempt = k == 2 ? Engine.Preempt.SWAP : Engine.Preempt.RECOMPUTE;
            List<Req> w = Workload.chat(SEED + 3, 10, 120);
            Engine e = run(c, w);
            es[k] = e;
            Stats s = new Stats(e.finished);
            System.out.printf("%-30s %10s %12s %12s %12s %12s %14s%n", names[k], num(e.occMs / e.busyMs, 1), pct(e.kvUsedTokMs / e.kvAllocTokMs),
                    num(e.outTokens / s.span * 1000, 0), sec(s.ttft(0.5)), sec(s.ttft(0.99)), num(e.preemptions, 0));
        }
        System.out.println("'KV usado' = tokens com KV de verdade ÷ tokens reservados, média no tempo.");
        System.out.printf("Recompute refez o prefill de %s tokens (%s do prefill total); swap moveu %s GB pela PCIe.%n",
                num(es[1].recomputeTokens, 0), pct((double) es[1].recomputeTokens / es[1].prefillComputed), num(es[2].swapBytes / 1e9, 1));
        System.out.println("A reserva contígua cabe 8 sequências (32.768 ÷ 4.096): a GPU fica com lote pequeno e a fila cresce.");
    }

    // ------------------------------------------------------------------ 4
    static void prefixCache() {
        title("4. Prefix caching: system prompt e histórico da conversa");
        System.out.println("Conversas de 1 a 8 voltas (0,25 conversa nova/s por 300 s), 3 system prompts (1.500, 900 e 2.400 tokens);");
        System.out.println("cada volta reenvia system prompt + histórico + mensagem nova. KV paginado.");
        System.out.printf("%-34s %14s %16s %12s %12s %12s%n", "configuração", "prompt do cache", "prefill feito", "TTFT p50", "TTFT p99", "GPU ocup.");
        Object[][] runs = {{"sem prefix cache, KV 8 GiB", false, 4096}, {"prefix cache, KV 8 GiB", true, 4096}, {"prefix cache, KV 2 GiB", true, 1024}};
        for (Object[] r : runs) {
            Engine.Cfg c = new Engine.Cfg();
            c.prefixCache = (Boolean) r[1];
            c.kvBlocks = (Integer) r[2];
            c.maxLen = 8192;
            List<Req> w = Workload.conversations(SEED + 4, 0.25, 300);
            Engine e = run(c, w);
            Stats s = new Stats(e.finished);
            System.out.printf("%-34s %14s %16s %12s %12s %12s%n", r[0], pct((double) e.cachedTokens / e.promptTokens), num(e.prefillComputed, 0),
                    ms(s.ttft(0.5)), ms(s.ttft(0.99)), pct(e.busyMs / s.span));
        }
        List<Req> w = Workload.conversations(SEED + 4, 0.25, 300);
        System.out.println(w.size() + " requisições. Com KV menor, o LRU despeja o histórico de quem está pensando na próxima mensagem.");
    }

    // ------------------------------------------------------------------ 5
    static void chunkedPrefill() {
        title("5. Prompt longo travando o decode: chunked prefill e desagregação");
        System.out.println("Chat a 6/s por 120 s + um documento de 16.000 tokens a cada 2 s (resposta de 100). KV de 16 GiB, max_len 32.768.");
        System.out.printf("%-34s %12s %12s %14s %14s %16s%n", "configuração", "ITL p50", "ITL p99", "ITL > 50 ms", "TTFT p50 curto", "TTFT médio longo");
        for (int chunk : new int[] {0, 2048, 512}) {
            Engine.Cfg c = new Engine.Cfg();
            c.kvBlocks = 8192;
            c.maxLen = 32768;
            c.maxSeqs = 128;
            c.chunk = chunk;
            List<Req> w = Workload.withLong(SEED + 5, 6, 120, 2);
            Engine e = run(c, w);
            print5(chunk == 0 ? "1 GPU, prefill inteiro" : "1 GPU, chunked " + chunk + " tokens/passo", List.of(e), e.finished);
        }
        // duas GPUs: lado a lado × prefill separado do decode
        {
            Engine.Cfg c = new Engine.Cfg();
            c.kvBlocks = 8192; c.maxLen = 32768; c.maxSeqs = 128; c.chunk = 512;
            Engine a = new Engine(c.copy()), b = new Engine(c.copy());
            List<Req> w = Workload.withLong(SEED + 5, 12, 120, 1);
            for (Req r : w) {
                a.advanceTo(r.arrival);
                b.advanceTo(r.arrival);
                (a.load() <= b.load() ? a : b).submit(r);
            }
            a.advanceTo(INF);
            b.advanceTo(INF);
            List<Req> all = new ArrayList<>(a.finished);
            all.addAll(b.finished);
            System.out.println("Duas GPUs, carga dobrada (chat 12/s + documento a cada 1 s):");
            print5("2 GPUs iguais, chunked 512", List.of(a, b), all);
        }
        for (int nP : new int[] {1, 2}) {
            Engine.Cfg dc = new Engine.Cfg();
            dc.kvBlocks = 8192; dc.maxLen = 32768; dc.maxSeqs = 128; dc.role = Engine.Role.DECODE;
            Engine d = new Engine(dc);
            Engine[] ps = new Engine[nP];
            for (int i = 0; i < nP; i++) {
                Engine.Cfg pc = dc.copy();
                pc.role = Engine.Role.PREFILL;
                pc.chunk = 8192;
                pc.handoff = d::submit;
                ps[i] = new Engine(pc);
            }
            List<Req> w = Workload.withLong(SEED + 5, 12, 120, 1);
            for (Req r : w) {
                for (Engine p : ps) p.advanceTo(r.arrival);
                d.advanceTo(r.arrival);
                ps[leastLoaded(ps)].submit(r);
            }
            for (Engine p : ps) p.advanceTo(INF);
            d.advanceTo(INF);
            List<Req> all = new ArrayList<>(d.finished);
            List<Engine> es = new ArrayList<>(List.of(ps));
            for (Engine p : ps) all.addAll(p.finished);
            es.add(d);
            print5(nP + " GPU" + (nP > 1 ? "s" : "") + " de prefill + 1 de decode", es, all);
            double span = new Stats(all).span, pb = 0;
            for (Engine p : ps) pb += p.busyMs;
            System.out.printf("  prefill ocupado %s do tempo (média por GPU); decode com lote médio de %s.%n", pct(pb / nP / span), num(d.occMs / d.busyMs, 1));
        }
        System.out.println("Sem chunking, o passo que engole 16.000 tokens leva ~853 ms, e todas as outras sequências esperam.");
        System.out.println("Na desagregação, o decode nunca divide o passo com um prefill; o preço é mover o KV (16.000 tokens = 2,1 GB, 84 ms a 25 GB/s).");
    }

    static void print5(String name, List<Engine> es, List<Req> fin) {
        Engine.DoubleList itl = new Engine.DoubleList();
        for (Engine e : es) for (int i = 0; i < e.itlShort.n; i++) itl.add(e.itlShort.a[i]);
        double[] s = itl.sorted();
        int over = 0;
        for (double v : s) if (v > 50) over++;
        List<Double> shortT = new ArrayList<>(), longT = new ArrayList<>();
        for (Req r : fin) (r.longPrompt ? longT : shortT).add(r.ttft());
        double[] st = shortT.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double lm = longT.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        System.out.printf("%-34s %12s %12s %14s %14s %16s%n", name, ms(pctl(s, 0.5)), ms(pctl(s, 0.99)), pct((double) over / s.length), ms(pctl(st, 0.5)), ms(lm));
    }

    // ------------------------------------------------------------------ 6
    static void routing() {
        title("6. Várias réplicas: para onde mandar cada requisição");
        System.out.println("4 réplicas com prefix cache (KV de 4 GiB cada); conversas a " + num(RATE6, 1) + " nova/s por 300 s.");
        System.out.printf("%-34s %14s %12s %12s %16s %18s%n", "roteamento", "prompt do cache", "TTFT p50", "TTFT p99", "TTFT ≤ 100 ms", "prefill máx/médio");
        String[] names = {"round-robin", "menos requisições em voo", "afinidade pela conversa", "afinidade com limite de carga"};
        for (int pol = 0; pol < 4; pol++) {
            Engine[] es = new Engine[4];
            for (int i = 0; i < 4; i++) {
                Engine.Cfg c = new Engine.Cfg();
                c.prefixCache = true;
                c.kvBlocks = 2048;
                c.maxLen = 8192;
                es[i] = new Engine(c);
            }
            List<Req> w = Workload.conversations(SEED + 6, RATE6, 300);
            int rr = 0;
            for (Req r : w) {
                for (Engine e : es) e.advanceTo(r.arrival);
                int target;
                if (pol == 0) target = rr++ % 4;
                else if (pol == 1) target = leastLoaded(es);
                else {
                    target = (int) Math.floorMod(Workload.mix(r.conv * 7919L + 13), 4L);
                    if (pol == 3) {
                        double avg = 0;
                        for (Engine e : es) avg += e.load();
                        avg /= 4;
                        if (es[target].load() > 1.5 * avg + 2) target = leastLoaded(es);
                    }
                }
                es[target].submit(r);
            }
            List<Req> all = new ArrayList<>();
            long cached = 0, prompt = 0, maxPre = 0, sumPre = 0;
            for (Engine e : es) {
                e.advanceTo(INF);
                all.addAll(e.finished);
                cached += e.cachedTokens;
                prompt += e.promptTokens;
                maxPre = Math.max(maxPre, e.prefillComputed);
                sumPre += e.prefillComputed;
            }
            Stats s = new Stats(all);
            long ok = all.stream().filter(r -> r.ttft() <= 100).count();
            System.out.printf("%-34s %14s %12s %12s %16s %18s%n", names[pol], pct((double) cached / prompt), ms(s.ttft(0.5)), ms(s.ttft(0.99)),
                    pct((double) ok / all.size()), num(maxPre / (sumPre / 4.0), 2) + "×");
        }
        System.out.println("Round-robin espalha a conversa: cada volta cai numa réplica que não tem o histórico.");
        System.out.println("O system prompt se repete em todas as réplicas, por isso até o round-robin acerta boa parte do cache;");
        System.out.println("o histórico da conversa só está numa delas. A afinidade concentra trabalho (prefill máx/médio maior);");
        System.out.println("o limite de carga é o freio para quando uma réplica ficar com conversas demais — nesta carga ele quase não dispara.");
    }

    static final double RATE6 = 1.2;

    static int leastLoaded(Engine[] es) {
        int best = 0;
        for (int i = 1; i < es.length; i++) if (es[i].load() < es[best].load()) best = i;
        return best;
    }

    // ------------------------------------------------------------------ utilidades

    static Engine run(Engine.Cfg c, List<Req> w) {
        Engine e = new Engine(c);
        for (Req r : w) e.submit(r);
        e.advanceTo(INF);
        return e;
    }

    static final class Stats {
        final double[] ttft, e2e;
        final double span;

        Stats(List<Req> fin) {
            ttft = fin.stream().mapToDouble(Req::ttft).sorted().toArray();
            e2e = fin.stream().mapToDouble(r -> r.done - r.arrival).sorted().toArray();
            double first = fin.stream().mapToDouble(r -> r.arrival).min().orElse(0);
            double last = fin.stream().mapToDouble(r -> r.done).max().orElse(1);
            span = last - first;
        }

        double ttft(double p) { return pctl(ttft, p); }

        double e2e(double p) { return pctl(e2e, p); }
    }

    static double pctl(double[] sorted, double p) {
        if (sorted.length == 0) return 0;
        int i = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
    }

    static String name(Engine.Batching b) {
        return switch (b) { case STATIC -> "estático"; case DYNAMIC -> "dinâmico"; case CONTINUOUS -> "contínuo"; };
    }

    static String pct(double x) { return String.format(Locale.ROOT, "%.1f%%", 100 * x).replace('.', ','); }

    static String num(double x, int d) { return String.format(Locale.ROOT, "%,." + d + "f", x).replace(',', '_').replace('.', ',').replace('_', '.'); }

    static String ms(double x) { return num(x, 1) + " ms"; }

    static String sec(double x) { return x >= 1000 ? num(x / 1000, 2) + " s" : num(x, 0) + " ms"; }
}
