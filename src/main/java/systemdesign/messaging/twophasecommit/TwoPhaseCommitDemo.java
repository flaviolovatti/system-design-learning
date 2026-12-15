package systemdesign.messaging.twophasecommit;

import static systemdesign.common.Console.title;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Demo do two-phase commit em 7 cenários.
 * Acompanhe a saída junto com docs/messaging/20-two-phase-commit.html.
 *
 * A transação é a mesma da Saga (exemplo 15): um pedido que reserva estoque, cobra o cartão e agenda a
 * entrega, cada parte num serviço com o seu próprio banco. Aqui, em vez de compensar, os três fazem
 * commit juntos ou nenhum faz.
 */
public class TwoPhaseCommitDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_happyPath();
        scenario2_voteNo();
        scenario3_participantDownBeforeVote();
        scenario4_participantCrashAfterYes();
        scenario5_coordinatorCrashBeforeDecision();
        scenario6_coordinatorCrashAfterDecision();
        scenario7_cost();
    }

    /** Montagem: um coordenador e três participantes com seus dados iniciais. */
    static final class Setup {
        final Sim sim = new Sim();
        final Coordinator coord = new Coordinator("coordenador", sim);
        final Participant estoque = new Participant("estoque", sim);
        final Participant pagamento = new Participant("pagamento", sim);
        final Participant entrega = new Participant("entrega", sim);
        final List<Participant> all = List.of(estoque, pagamento, entrega);

        Setup() {
            estoque.data.put("sku-42", 5);
            pagamento.data.put("conta-ana", 200);
            entrega.data.put("slot-terça", 3);
            for (Participant p : all) p.peers = all.stream().filter(o -> o != p).toList();
        }

        Map<Participant, Participant.Op> order(int price) {
            Map<Participant, Participant.Op> ops = new LinkedHashMap<>();
            ops.put(estoque, new Participant.Op("sku-42", -1));
            ops.put(pagamento, new Participant.Op("conta-ana", -price));
            ops.put(entrega, new Participant.Op("slot-terça", -1));
            return ops;
        }

        void state() {
            System.out.printf("  estado: estoque sku-42=%d · pagamento conta-ana=%d · entrega slot-terça=%d%n",
                    estoque.data.get("sku-42"), pagamento.data.get("conta-ana"), entrega.data.get("slot-terça"));
        }
    }

    static void scenario1_happyPath() {
        title("Cenário 1 — Caminho feliz: pedido de R$ 120 (rede 1 ms, fsync 2 ms)");
        Setup s = new Setup();
        boolean[] result = new boolean[1];
        s.coord.begin("tx-1", s.order(120), ok -> result[0] = ok);
        s.sim.runAll();
        print(s.sim.timeline);
        s.state();
        System.out.printf("  resultado: %s · %d mensagens · %d fsyncs · %.1f ms até o END%n",
                result[0] ? "COMMIT" : "ABORT", s.sim.messages, s.sim.fsyncs, s.coord.latenciesMs.get(0));
        System.out.println("  » Duas idas e voltas (PREPARE/voto, decisão/ack) e um fsync em cada passo que precisa sobreviver a crash.");
    }

    static void scenario2_voteNo() {
        title("Cenário 2 — Um participante vota NÃO: pedido de R$ 300 com R$ 200 na conta");
        Setup s = new Setup();
        s.coord.begin("tx-2", s.order(300), ok -> { });
        s.sim.runAll();
        print(s.sim.timeline);
        s.state();
        System.out.println("  » Um NÃO basta para abortar. Quem já tinha votado SIM descarta e solta os locks: nada mudou em lugar nenhum.");
        System.out.println("  » Não há compensação (como na Saga): nada foi aplicado antes da decisão.");
    }

    static void scenario3_participantDownBeforeVote() {
        title("Cenário 3 — Entrega fora do ar antes de votar: o coordenador espera o timeout (2 s)");
        Setup s = new Setup();
        s.sim.setUp("entrega", false);
        s.coord.begin("tx-3", s.order(120), ok -> { });
        s.sim.runUntil(5_000);
        s.sim.setUp("entrega", true);
        s.sim.runAll();
        print(s.sim.timeline);
        s.state();
        System.out.printf("  estoque e pagamento seguraram os locks por %.0f ms esperando o voto que não veio%n", s.estoque.lockHoldMs.get(0));
        System.out.println("  » Antes de votar SIM, qualquer um pode abortar. Sem resposta, o coordenador presume NÃO: seguro, só demora o timeout.");
    }

    static void scenario4_participantCrashAfterYes() {
        title("Cenário 4 — Pagamento cai DEPOIS de votar SIM e volta em t=5 s");
        Setup s = new Setup();
        s.pagamento.crashAfterVote = true;
        s.coord.begin("tx-4", s.order(120), ok -> { });
        s.sim.runUntil(5_000);
        s.pagamento.recover();
        s.sim.runAll();
        print(compact(s.sim.timeline));
        s.state();
        System.out.println("  » Ao voltar, o pagamento acha PREPARED sem COMMIT/ABORT no log: está EM DÚVIDA. Retoma os locks e pergunta.");
        System.out.println("  » Ele NÃO pode decidir sozinho: votou SIM, e o coordenador pode ter decidido COMMIT (e decidiu).");
    }

    static void scenario5_coordinatorCrashBeforeDecision() {
        title("Cenário 5 — O coordenador cai com os 3 votos SIM, antes de gravar a decisão; volta em t=30 s");
        Setup s = new Setup();
        for (Participant p : s.all) p.cooperativeTermination = true;
        s.coord.crashPoint = Coordinator.CrashPoint.BEFORE_DECISION;
        s.coord.begin("tx-5", s.order(120), ok -> { });
        for (Participant p : s.all) s.sim.after(1_000, () -> p.askAboutDecision("tx-5"));
        Coordinator other = new Coordinator("coordenador-2", s.sim);
        int[] rejected = {0}, tried = {0};
        for (int i = 1; i <= 29; i++) {
            int n = i;
            s.sim.after(i * 1_000.0, () -> {
                tried[0]++;
                Map<Participant, Participant.Op> buy = new LinkedHashMap<>();
                buy.put(s.estoque, new Participant.Op("sku-42", -1));
                other.begin("tx-cliente-" + n, buy, ok -> { if (!ok) rejected[0]++; });
            });
        }
        s.sim.after(30_000, s.coord::recover);
        s.sim.runAll();
        print(compact(s.sim.timeline));
        s.state();
        System.out.printf("  sku-42 ficou travado por %.1f s; %d de %d compras de outros clientes foram recusadas (\"sku-42 travada pela tx-5\")%n",
                s.estoque.lockHoldMs.get(0) / 1000, rejected[0], tried[0]);
        System.out.println("  » Os três votaram SIM e nenhum sabe a decisão. Perguntar uns aos outros não ajuda: todos estão em dúvida.");
        System.out.println("  » Esse é o BLOQUEIO do 2PC: com o coordenador fora, os participantes não podem nem commitar nem abortar.");
        System.out.println("  » Ao voltar sem decisão no log, o coordenador responde ABORT (presumed abort). Nada foi perdido, mas tudo esperou.");
    }

    static void scenario6_coordinatorCrashAfterDecision() {
        title("Cenário 6 — O coordenador grava COMMIT, avisa só o estoque e cai; volta em t=30 s");
        for (boolean coop : new boolean[]{false, true}) {
            Setup s = new Setup();
            s.sim.trace = coop;
            for (Participant p : s.all) p.cooperativeTermination = coop;
            s.coord.crashPoint = Coordinator.CrashPoint.AFTER_DECISION_PARTIAL;
            s.coord.begin("tx-6", s.order(120), ok -> { });
            for (Participant p : s.all) s.sim.after(1_000, () -> p.askAboutDecision("tx-6"));
            s.sim.after(30_000, s.coord::recover);
            s.sim.runAll();
            if (coop) print(compact(s.sim.timeline));
            System.out.printf("  %-34s pagamento em dúvida por %5.1f s · entrega por %5.1f s%n",
                    coop ? "com terminação cooperativa:" : "só perguntando ao coordenador:", s.pagamento.lockHoldMs.get(0) / 1000, s.entrega.lockHoldMs.get(0) / 1000);
            if (coop) s.state();
        }
        System.out.println("  » COMMIT gravado no log do coordenador = a transação aconteceu. Ao voltar, ele relê o log e reenvia.");
        System.out.println("  » Se um participante já sabe a decisão, os outros podem perguntar a ele e não precisam esperar o coordenador.");
    }

    static void scenario7_cost() {
        title("Cenário 7 — O preço: quanto tempo os locks ficam presos (fsync 2 ms, 20 pedidos em sequência)");
        System.out.printf("  %-32s %16s %18s %22s%n", "", "latência do 2PC", "lock preso por", "máx. pedidos/s no sku-42");
        for (double lat : new double[]{0.5, 5, 40}) {
            Setup s = new Setup();
            s.sim.trace = false;
            s.sim.latencyMs = lat;
            s.estoque.data.put("sku-42", 1_000);
            s.pagamento.data.put("conta-ana", 1_000_000);
            s.entrega.data.put("slot-terça", 1_000);
            runSequential(s, 20);
            double hold = s.estoque.lockHoldMs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double latency = s.coord.latenciesMs.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            String label = lat == 0.5 ? "mesma zona (0,5 ms por mensagem)" : lat == 5 ? "zonas vizinhas (5 ms)" : "outra região (40 ms)";
            System.out.printf("  %-32s %13.1f ms %15.1f ms %22.0f%n", label, latency, hold, 1000 / hold);
        }
        System.out.printf("  %-32s %13.1f ms %15.1f ms %22.0f%n", "banco só (estimativa: 1 fsync)", 2.0, 2.0, 500.0);
        System.out.println("  » Num banco só, o lock dura um fsync. No 2PC, dura do PREPARE ao COMMIT: 3 fsyncs e 2 mensagens (voto e decisão), no mínimo.");
        System.out.println("  » Num item disputado, isso limita a vazão: só um pedido por vez segura o sku-42.");
    }

    // ---------- helpers ----------

    static void runSequential(Setup s, int n) {
        int[] left = {n};
        Runnable[] next = new Runnable[1];
        next[0] = () -> {
            if (left[0]-- <= 0) return;
            s.coord.begin("tx-seq-" + left[0], s.order(10), ok -> next[0].run());
        };
        next[0].run();
        s.sim.runAll();
    }

    static void print(List<String> lines) {
        lines.forEach(l -> System.out.println("  " + l));
    }

    /** Resume as perguntas repetidas "em dúvida" (uma por segundo) em uma linha. */
    static List<String> compact(List<String> lines) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        int skipped = 0;
        for (String l : lines) {
            boolean repetitive = l.contains("qual a decisão") || l.contains("você sabe a decisão") || l.contains("também estou em dúvida")
                    || l.contains("tx-cliente") || l.contains("coordenador-2");
            if (repetitive && out.stream().anyMatch(o -> sameKind(o, l))) {
                skipped++;
                continue;
            }
            if (skipped > 0) {
                out.add(omitted(skipped));
                skipped = 0;
            }
            out.add(l);
        }
        if (skipped > 0) out.add(omitted(skipped));
        return out;
    }

    private static String omitted(int n) {
        return "        … (" + n + (n == 1 ? " mensagem parecida omitida)" : " mensagens parecidas omitidas)");
    }

    private static boolean sameKind(String a, String b) {
        return a.substring(14).replaceAll("tx-cliente-\\d+", "tx-cliente-N").replaceAll("\\(perdida.*", "")
                .equals(b.substring(14).replaceAll("tx-cliente-\\d+", "tx-cliente-N").replaceAll("\\(perdida.*", ""));
    }
}
