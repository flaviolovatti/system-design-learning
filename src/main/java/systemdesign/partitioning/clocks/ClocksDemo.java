package systemdesign.partitioning.clocks;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.clocks.CausalSim.Event;
import systemdesign.partitioning.clocks.CausalSim.Kind;
import systemdesign.partitioning.clocks.Clocks.HlcTs;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de relógios físicos, Lamport, vector clocks e HLC em 6 cenários.
 * Acompanhe a saída junto com docs/partitioning/28-logical-clocks.html.
 */
public class ClocksDemo {

    static final String[] NAMES = {"A", "B", "C", "D", "E"};

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_physicalClocksLie();
        scenario2_lamport();
        scenario3_vectorCost();
        scenario4_hlc();
        scenario5_lww();
        scenario6_uncertainty();
    }

    /** Três nós com relógios ligeiramente errados: mensagens que "chegam antes de sair". */
    static Clocks.Physical[] skewedTrio() {
        return new Clocks.Physical[]{new Clocks.Physical(0, 20), new Clocks.Physical(-40, 0), new Clocks.Physical(25, -30)};
    }

    static void scenario1_physicalClocksLie() {
        title("Cenário 1 — Relógios físicos mentem: A certo, B 40 ms atrasado, C 25 ms adiantado (10 s, 3 nós)");
        CausalSim sim = new CausalSim(skewedTrio(), 1);
        sim.run(10_000);
        List<Event> recvs = sim.events.stream().filter(e -> e.kind() == Kind.RECV).toList();
        long physInv = recvs.stream().filter(r -> r.phys() < r.cause().phys()).count();
        long physTie = recvs.stream().filter(r -> r.phys() == r.cause().phys()).count();
        long lamInv = recvs.stream().filter(r -> r.lamport() <= r.cause().lamport()).count();
        long hlcInv = recvs.stream().filter(r -> r.hlc().compareTo(r.cause().hlc()) <= 0).count();
        System.out.printf("  %s eventos, %s mensagens (pares envio → recebimento, que são causais)%n", fmt(sim.events.size()), fmt(recvs.size()));
        System.out.printf("  %-34s %12s %10s%n", "", "invertidos", "empatados");
        System.out.printf("  %-34s %12s %10s%n", "timestamp físico", fmt(physInv) + " (" + pct(physInv, recvs.size()) + ")", fmt(physTie));
        System.out.printf("  %-34s %12s %10s%n", "Lamport", fmt(lamInv), "—");
        System.out.printf("  %-34s %12s %10s%n", "HLC", fmt(hlcInv), "—");
        Event ex = recvs.stream().filter(r -> r.phys() < r.cause().phys() && r.node() == 1).findFirst().orElseThrow();
        System.out.printf("  exemplo: %s envia em t real %.1f ms (relógio %d) → %s recebe em t real %.1f ms (relógio %d): \"chegou %d ms antes de sair\"%n",
                NAMES[ex.cause().node()], ex.cause().trueMs(), ex.cause().phys(), NAMES[ex.node()], ex.trueMs(), ex.phys(), ex.cause().phys() - ex.phys());

        Clocks.Physical[] stepped = {new Clocks.Physical(0, 0), new Clocks.Physical(0, 0), new Clocks.Physical(80, 0).stepAt(5_000, -80)};
        CausalSim s2 = new CausalSim(stepped, 2);
        s2.run(10_000);
        long overlap = s2.events.stream().filter(e -> e.node() == 2 && e.trueMs() >= 5_000 && e.phys() < 5_080).count();
        System.out.printf("  C estava 80 ms adiantado e o NTP corrige de uma vez em t=5 s: %d eventos de C ficam com relógio MENOR que o de um evento anterior dele mesmo%n", overlap);
        System.out.println("  » Um timestamp físico não garante nem a ordem dentro de um único nó. Por isso System.nanoTime() (monotônico) mede intervalos,");
        System.out.println("    e System.currentTimeMillis() não serve para ordenar eventos.");
    }

    static void scenario2_lamport() {
        title("Cenário 2 — Lamport: respeita a causalidade, mas não enxerga a concorrência");
        CausalSim sim = new CausalSim(skewedTrio(), 1);
        sim.run(10_000);
        List<Event> ev = sim.events;
        System.out.printf("  %s eventos; pares de eventos em nós diferentes, sorteados%n", fmt(ev.size()));
        System.out.printf("  %-38s %10s %14s %18s%n", "", "pares", "concorrentes", "L(a)<L(b) e a→b");
        Event[] example = null;
        for (double window : new double[]{Double.MAX_VALUE, 5}) {
            Random rnd = new Random(5);
            int pairs = 0, concurrent = 0, lamportBefore = 0, causal = 0;
            for (int i = 0; pairs < 50_000 && i < 5_000_000; i++) {
                int ia = rnd.nextInt(ev.size());
                int ib = window == Double.MAX_VALUE ? rnd.nextInt(ev.size()) : Math.min(ev.size() - 1, Math.max(0, ia + rnd.nextInt(21) - 10));
                Event a = ev.get(ia), b = ev.get(ib);
                if (a.node() == b.node() || Math.abs(a.trueMs() - b.trueMs()) > window) continue;
                pairs++;
                if (Clocks.Vector.concurrent(a.vector(), b.vector())) concurrent++;
                if (a.lamport() < b.lamport()) {
                    lamportBefore++;
                    if (Clocks.Vector.happenedBefore(a.vector(), b.vector())) causal++;
                    else if (example == null && window != Double.MAX_VALUE) example = new Event[]{a, b};
                }
            }
            System.out.printf("  %-38s %10s %14s %18s%n", window == Double.MAX_VALUE ? "quaisquer dois eventos" : "eventos a até 5 ms um do outro",
                    fmt(pairs), pct(concurrent, pairs), pct(causal, lamportBefore));
        }
        System.out.printf("  exemplo: evento de %s com L=%d e evento de %s com L=%d são concorrentes: vetores %s e %s%n",
                NAMES[example[0].node()], example[0].lamport(), NAMES[example[1].node()], example[1].lamport(), Arrays.toString(example[0].vector()), Arrays.toString(example[1].vector()));
        System.out.println("  » Eventos distantes quase sempre são causais (as mensagens já ligaram tudo), e aí a ordem do Lamport acerta.");
        System.out.println("  » Os eventos próximos são os que importam num conflito, e ali o Lamport ordena pares que não têm relação nenhuma.");
        System.out.println("  » a → b implica L(a) < L(b); o contrário não vale. Serve para ordenar de forma coerente, não para detectar conflitos.");
    }

    static void scenario3_vectorCost() {
        title("Cenário 3 — Vector clocks detectam concorrência, mas o carimbo cresce com o número de nós");
        System.out.printf("  %-26s %12s %12s %14s%n", "", "3 nós", "100 nós", "1.000 nós");
        System.out.printf("  %-26s %12s %12s %14s%n", "vector clock (8 B por nó)", "24 B", "800 B", "8.000 B");
        System.out.printf("  %-26s %12s %12s %14s%n", "Lamport", "8 B", "8 B", "8 B");
        System.out.printf("  %-26s %12s %12s %14s%n", "HLC (48 + 16 bits)", "8 B", "8 B", "8 B");
        System.out.println("  » Só o vector clock diz \"estes dois são concorrentes: guarde os dois\" (o carrinho do Dynamo, exemplo 10; os CRDTs do exemplo 26).");
        System.out.println("  » Por isso ele aparece por CHAVE, com poucos nós escrevendo (as réplicas), e não como relógio do cluster inteiro.");
    }

    static void scenario4_hlc() {
        title("Cenário 4 — HLC: causalidade do Lamport, perto da hora real, em 64 bits");
        for (double[] cfg : new double[][]{{1, 5}, {0.02, 0.1}}) {
            CausalSim sim = new CausalSim(skewedTrio(), 3);
            sim.minLatencyMs = cfg[0] < 1 ? 0.05 : 1;
            sim.maxLatencyMs = cfg[0] < 1 ? 0.5 : 10;
            setGaps(sim, cfg[0], cfg[1]);
            sim.run(cfg[0] < 1 ? 200 : 10_000);
            long maxAheadOfOwn = 0;
            double maxHlcVsTrue = 0, maxPhysVsTrue = 0;
            for (Event e : sim.events) {
                maxAheadOfOwn = Math.max(maxAheadOfOwn, e.hlc().l() - e.phys());
                maxHlcVsTrue = Math.max(maxHlcVsTrue, Math.abs(e.hlc().l() - e.trueMs()));
                maxPhysVsTrue = Math.max(maxPhysVsTrue, Math.abs(e.phys() - e.trueMs()));
            }
            int maxC = Arrays.stream(sim.hlc).mapToInt(h -> h.maxCounter).max().orElse(0);
            long lastLamport = sim.events.stream().mapToLong(Event::lamport).max().orElse(0);
            Event last = sim.events.get(sim.events.size() - 1);
            System.out.printf("  %s: %s eventos em %.0f ms%n", cfg[0] < 1 ? "rajada (um evento a cada 0,02–0,1 ms por nó)" : "ritmo normal (um evento a cada 1–5 ms por nó)",
                    fmt(sim.events.size()), last.trueMs());
            System.out.printf("      HLC à frente do relógio do próprio nó: no máximo %d ms (o maior deslocamento entre relógios é 65 ms)%n", maxAheadOfOwn);
            System.out.printf("      distância da hora real: HLC até %.0f ms · relógio físico até %.0f ms%n", maxHlcVsTrue, maxPhysVsTrue);
            System.out.printf("      maior contador lógico: %d (cabe com folga em 16 bits) · último Lamport: %s, um número sem relação com a hora%n", maxC, fmt(lastLamport));
            System.out.printf("      último carimbo HLC: %s → um long: %d%n", last.hlc(), last.hlc().packed());
        }
        System.out.println("  » A parte física acompanha o relógio mais adiantado que o nó já viu; o contador só cresce dentro do mesmo milissegundo.");
        System.out.println("  » Quanto pior o NTP, mais o HLC se afasta da hora real: ele herda o erro do relógio mais adiantado.");
    }

    static void scenario5_lww() {
        title("Cenário 5 — Last-write-wins: 1.000 incrementos em sequência, passando de nó em nó (A certo, B −40 ms, C +25 ms)");
        System.out.printf("  %-26s %14s %20s%n", "carimbo da escrita", "valor final", "incrementos perdidos");
        for (boolean useHlc : new boolean[]{false, true}) {
            Clocks.Physical[] phys = skewedTrio();
            Clocks.Hlc[] hlc = {new Clocks.Hlc(), new Clocks.Hlc(), new Clocks.Hlc()};
            Random rnd = new Random(9);
            long storedValue = 0;
            HlcTs storedTs = new HlcTs(Long.MIN_VALUE / 4, 0);
            int storedNode = -1;
            double t = 0;
            for (int step = 0; step < 1000; step++) {
                int node = rnd.nextInt(3);
                t += 1 + rnd.nextDouble() * 4;
                long pt = phys[node].read(t);
                long read = storedValue;                                   // lê o valor atual (e o seu carimbo)
                if (useHlc && storedTs.l() > Long.MIN_VALUE / 8) hlc[node].receive(storedTs, pt);
                HlcTs ts = useHlc ? hlc[node].now(pt) : new HlcTs(pt, 0);
                boolean wins = ts.compareTo(storedTs) > 0 || (ts.compareTo(storedTs) == 0 && node > storedNode);
                if (wins) {
                    storedValue = read + 1;
                    storedTs = ts;
                    storedNode = node;
                }
            }
            System.out.printf("  %-26s %14d %20d%n", useHlc ? "HLC" : "relógio físico", storedValue, 1000 - storedValue);
        }
        System.out.println("  » Com relógio físico, quem lê um valor escrito pelo C (adiantado) e escreve pelo B (atrasado) carimba a escrita NOVA com um");
        System.out.println("    horário MENOR que o da antiga: o LWW descarta justamente a mais recente. Com HLC, ler o valor já empurra o relógio para frente.");
    }

    static void scenario6_uncertainty() {
        title("Cenário 6 — Sem mensagem entre eles: escreve num nó, lê em outro logo depois (5 nós, deslocamentos de até ±125 ms)");
        Random rnd = new Random(13);
        Clocks.Physical[] phys = new Clocks.Physical[5];
        for (int i = 0; i < 5; i++) phys[i] = new Clocks.Physical(-125 + rnd.nextDouble() * 250, 0);
        long maxOffset = 250;
        int pairs = 10_000, stale = 0, restarts = 0, needless = 0;
        for (int i = 0; i < pairs; i++) {
            double t = 1_000 + i * 10;
            int w = rnd.nextInt(5), r = rnd.nextInt(5);
            long writeTs = phys[w].read(t);                      // escrita confirmada em t
            double readAt = t + rnd.nextDouble() * 50;           // a leitura começa DEPOIS, no tempo real
            long readTs = phys[r].read(readAt);
            long laterTs = phys[rnd.nextInt(5)].read(readAt + rnd.nextDouble() * 50);   // outra escrita, depois do início da leitura
            if (writeTs > readTs) stale++;
            if (writeTs > readTs && writeTs <= readTs + maxOffset) restarts++;
            if (laterTs > readTs && laterTs <= readTs + maxOffset) needless++;
        }
        System.out.printf("  %s pares escrita → leitura; a escrita terminou antes de a leitura começar (até 50 ms antes)%n", fmt(pairs));
        System.out.printf("  %-44s %16s %18s%n", "", "leituras velhas", "custo");
        System.out.printf("  %-44s %16s %18s%n", "ler no carimbo do próprio relógio", fmt(stale) + " (" + pct(stale, pairs) + ")", "—");
        System.out.printf("  %-44s %16s %18s%n", "janela de incerteza de 250 ms (CockroachDB)", "0", fmt(restarts) + " reinícios");
        System.out.printf("  %-44s %16s %18s%n", "commit wait de 250 ms (estilo Spanner)", "0", "+250 ms por escrita");
        System.out.printf("  dos reinícios possíveis, %s seriam por escritas que começaram DEPOIS da leitura: desnecessários, mas inevitáveis sem saber a hora certa%n", fmt(needless));
        System.out.println("  » Aqui não há mensagem entre quem escreve e quem lê: a causalidade passou por fora (o usuário viu o \"salvo\" e clicou de novo).");
        System.out.println("    Nem Lamport nem HLC enxergam isso. Só limitar o erro do relógio resolve: incerteza no leitor ou espera no escritor.");
        System.out.println("  » O Spanner usa relógios atômicos e GPS (TrueTime) para o erro ficar em poucos ms, e a espera ficar barata.");
    }

    // ---------- helpers ----------

    /** Ajusta o intervalo entre ações de cada nó (padrão: 1–5 ms). */
    static void setGaps(CausalSim sim, double min, double max) {
        sim.minGapMs = min;
        sim.maxGapMs = max;
    }

    static String pct(long a, long b) {
        return b == 0 ? "—" : String.format("%.1f%%", 100.0 * a / b);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
