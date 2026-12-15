package systemdesign.partitioning.consistency;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.consistency.Systems.Kind;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de modelos de consistência com um verificador de linearizabilidade, em 5 cenários.
 * Acompanhe a saída junto com docs/partitioning/54-consistency-models.html.
 */
public class ConsistencyDemo {

    static final int HISTORIES = 300, CLIENTS = 4, OPS = 6;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_anatomy();
        scenario2_matrix();
        scenario3_counterexamples();
        scenario4_lag();
        scenario5_checkerCost();
    }

    /** Dois históricos de 3 operações que só diferem numa leitura. */
    static void scenario1_anatomy() {
        title("Cenário 1 — Anatomia: o mesmo padrão, um valor diferente");
        List<Op> h1 = List.of(new Op(0, 0, true, 1, 0, 10), new Op(1, 1, false, 1, 2, 4), new Op(2, 2, false, 1, 5, 6));
        List<Op> h2 = List.of(new Op(0, 0, true, 1, 0, 10), new Op(1, 1, false, 1, 2, 4), new Op(2, 2, false, 0, 5, 6));
        for (List<Op> h : List.of(h1, h2)) {
            System.out.println(h == h1 ? "  histórico A (C0 escreve 1; C1 lê durante; C2 lê depois de C1 terminar):" : "  histórico B (igual, mas C2 lê o valor antigo, 0):");
            Op.normalize(h).forEach(o -> System.out.println("    " + o.show()));
            Checkers.Linearization lin = Checkers.linearizable(h);
            System.out.printf("    linearizável: %s%s · sequencial: %s · causal: %s%n", lin.ok() ? "SIM" : "NÃO",
                    lin.ok() ? " (ordem: " + lin.order().stream().map(o -> "C" + o.client() + (o.write() ? " w" : " r→") + o.value()).toList() + ")" : "",
                    Checkers.sequential(h) ? "SIM" : "NÃO", Checkers.causal(h) ? "SIM" : "NÃO");
        }
        System.out.println("  » B é o \"novo, depois velho\": C1 já viu 1, e C2, que começou depois de C1 terminar, viu 0.");
        System.out.println("    Não há instante para a escrita que explique as duas leituras. Sem a regra do tempo real (sequencial), há:");
        System.out.println("    basta pôr a leitura de C2 antes da escrita.");
    }

    /** Seis implementações, 300 históricos cada: quantos violam cada modelo. */
    static void scenario2_matrix() {
        title("Cenário 2 — Seis implementações × cinco garantias (300 históricos de 4 clientes × 6 operações)");
        System.out.printf("  %-36s %10s %10s %8s %8s %9s %9s%n", "", "linearizável", "sequencial", "causal", "RYW", "monotônica", "concorr.");
        for (Kind k : Kind.values()) {
            int lin = 0, seq = 0, cau = 0, ryw = 0, mr = 0;
            double conc = 0;
            for (int s = 0; s < HISTORIES; s++) {
                List<Op> h = Systems.history(k, CLIENTS, OPS, 1000L * k.ordinal() + s, 20);
                conc += Op.concurrency(h);
                if (!Checkers.linearizable(h).ok()) lin++;
                if (!Checkers.sequential(h)) seq++;
                if (!Checkers.causal(h)) cau++;
                if (!Checkers.readYourWrites(h)) ryw++;
                if (!Checkers.monotonicReads(h)) mr++;
            }
            System.out.printf("  %-36s %10s %10s %8s %8s %9s %9.2f%n", k.label, pct(lin), pct(seq), pct(cau), pct(ryw), pct(mr), conc / HISTORIES);
        }
        System.out.println("  (porcentagem dos históricos que VIOLAM a garantia; concorr. = operações em andamento, em média, no meio de cada uma)");
        System.out.println("  » Quórum R+W>N sem write-back não é linearizável: a leitura pode pegar a escrita nova numa réplica e a seguinte, a velha.");
        System.out.println("  » Réplica fixa por cliente dá as garantias de sessão sem nada de linearizabilidade.");
    }

    /** O núcleo de cada anomalia, reduzido ao mínimo de operações. */
    static void scenario3_counterexamples() {
        title("Cenário 3 — Contraexemplos mínimos (o verificador tira operações enquanto continua não linearizável)");
        for (Kind k : Kind.values()) {
            List<Op> found = null;
            int tried = 0;
            for (int s = 0; s < HISTORIES && found == null; s++) {
                tried++;
                List<Op> h = Systems.history(k, CLIENTS, OPS, 1000L * k.ordinal() + s, 20);
                if (!Checkers.linearizable(h).ok()) found = h;
            }
            if (found == null) {
                System.out.printf("  %s: nenhum histórico não linearizável em %d%n", k.label, tried);
                continue;
            }
            List<Op> min = Checkers.minimalCounterexample(found);
            System.out.printf("  %s (histórico %d, %d operações → %d):%n", k.label, tried, found.size(), min.size());
            min.forEach(o -> System.out.println("    " + o.show()));
        }
    }

    /** Quanto maior o atraso de replicação, mais históricos quebram. */
    static void scenario4_lag() {
        title("Cenário 4 — Atraso de replicação × violações (300 históricos cada)");
        System.out.printf("  %-22s %14s %14s %16s%n", "atraso médio extra", "assíncrona: lin.", "assíncrona: monot.", "réplica fixa: lin.");
        for (double lag : new double[]{0, 5, 20, 80}) {
            int linA = 0, mrA = 0, linS = 0;
            for (int s = 0; s < HISTORIES; s++) {
                List<Op> a = Systems.history(Kind.ASYNC, CLIENTS, OPS, 7000 + s, lag);
                List<Op> st = Systems.history(Kind.STICKY, CLIENTS, OPS, 9000 + s, lag);
                if (!Checkers.linearizable(a).ok()) linA++;
                if (!Checkers.monotonicReads(a)) mrA++;
                if (!Checkers.linearizable(st).ok()) linS++;
            }
            System.out.printf("  %-22s %14s %14s %16s%n", String.format("%.0f ms", lag), pct(linA), pct(mrA), pct(linS));
        }
        System.out.println("  » Mesmo com atraso extra 0 ainda há violações: a mensagem para a réplica leva o mesmo que a resposta ao cliente.");
    }

    /** O preço de verificar: a busca explode com a concorrência, e a memoização segura a explosão. */
    static void scenario5_checkerCost() {
        title("Cenário 5 — Custo do verificador (24 operações; 20 históricos sintéticos de cada tipo)");
        System.out.printf("  %-9s %-13s %-9s %14s %20s %20s %13s%n", "clientes", "concorrência", "tipo", "nós com memo", "nós sem memo (med.)", "nós sem memo (máx.)", "tempo (memo)");
        Random rnd = new Random(5);
        long limit = 5_000_000L;
        for (int clients : new int[]{2, 4, 8, 12}) {
            for (boolean broken : new boolean[]{false, true}) {
                long memoNodes = 0;
                List<Long> plain = new ArrayList<>();
                int gaveUp = 0;
                double conc = 0, nanos = 0;
                for (int i = 0; i < 20; i++) {
                    List<Op> h = synthetic(rnd, clients, 24 / clients, 8, broken);
                    conc += Op.concurrency(h);
                    long t0 = System.nanoTime();
                    Checkers.Linearization m = Checkers.linearizable(h, true, 50_000_000L);
                    nanos += System.nanoTime() - t0;
                    Checkers.Linearization p = Checkers.linearizable(h, false, limit);
                    memoNodes += m.nodes();
                    plain.add(p.nodes());
                    if (p.gaveUp()) gaveUp++;
                    if (m.ok() == broken) throw new IllegalStateException("gerador sintético errou o tipo do histórico");
                }
                plain.sort(null);
                String max = gaveUp > 0 ? String.format("> %,d (%d de 20)", limit, gaveUp) : String.format("%,d", plain.get(19));
                System.out.printf("  %-9d %-13s %-9s %14s %20s %20s %10.2f ms%n", clients, String.format("%.1f", conc / 20), broken ? "quebrado" : "ok",
                        String.format("%,d", memoNodes / 20), plain.get(10) > limit ? String.format("> %,d", limit) : String.format("%,d", plain.get(10)), max, nanos / 20 / 1e6);
            }
        }
        System.out.println("  (nós = estados da busca visitados por histórico; sem memo, a busca para em 5 milhões; tempo medido nesta máquina, varia)");
        System.out.println("  » Um histórico quebrado é o caro: para provar que NÃO existe ordem, a busca precisa esgotar as possibilidades.");
        System.out.println("  » Verificar linearizabilidade é NP-completo no caso geral; por isso o Jepsen verifica uma chave por vez (linearizabilidade é local).");
    }

    // ---------- helpers ----------

    /**
     * Histórico linearizável por construção: cada operação ganha um instante dentro do seu intervalo, e as leituras
     * devolvem o valor da última escrita antes desse instante. "Quebrado": uma leitura passa a devolver o valor
     * inicial mesmo depois de uma escrita já terminada antes dela.
     */
    static List<Op> synthetic(Random rnd, int clients, int opsPer, double maxDur, boolean broken) {
        record P(int client, boolean write, double start, double end, double point) {
        }
        List<P> ps = new ArrayList<>();
        for (int c = 0; c < clients; c++) {
            double t = rnd.nextDouble();
            for (int i = 0; i < opsPer; i++) {
                double d = 0.2 + rnd.nextDouble() * maxDur;
                ps.add(new P(c, rnd.nextBoolean(), t, t + d, t + rnd.nextDouble() * d));
                t += d + rnd.nextDouble() * 0.5;
            }
        }
        ps.sort(Comparator.comparingDouble(P::point));
        List<Op> ops = new ArrayList<>();
        int value = 0, next = 1;
        for (P p : ps) {
            if (p.write()) value = next++;
            ops.add(new Op(0, p.client(), p.write(), value, p.start(), p.end()));
        }
        if (broken) {
            for (int i = ops.size() - 1; i >= 0; i--) {
                Op r = ops.get(i);
                if (r.write() || r.value() == 0) continue;
                boolean writeBefore = ops.stream().anyMatch(w -> w.write() && w.end() < r.start());
                if (writeBefore) {
                    ops.set(i, new Op(0, r.client(), false, 0, r.start(), r.end()));
                    break;
                }
            }
        }
        return Op.normalize(ops);
    }

    static String pct(int n) {
        return String.format("%.1f%%", 100.0 * n / HISTORIES);
    }
}
