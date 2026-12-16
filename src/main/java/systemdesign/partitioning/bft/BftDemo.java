package systemdesign.partitioning.bft;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Demo de tolerância a falhas bizantinas com PBFT: por que 3f + 1, o caminho de três fases,
 * custo em mensagens, primária que equivoca, réplica que mente na resposta, troca de visão por timeout
 * e checkpoint com coleta de lixo do log. Acompanhe com docs/partitioning/85-byzantine-fault-tolerance.html.
 */
public class BftDemo {

    static final long MS = 1000;
    static final int NONE = 1_000_000_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_quorums();
        scenario2_normalCase();
        scenario3_cost();
        scenario4_equivocation();
        scenario5_liar();
        scenario6_viewChange();
        scenario7_checkpoint();
    }

    static Pbft.Options base(int n) {
        return new Pbft.Options(n, MS, 0, 0, 0, 50 * MS, NONE, NONE, true, 85);
    }

    static Pbft.Options jittered(int n, long timeoutUs, int k, double spikeProb) {
        return new Pbft.Options(n, 500, 300, spikeProb, 30 * MS, timeoutUs, k, k >= NONE ? NONE : 2 * k, true, 85);
    }

    // ------------------------------------------------------------------ 1
    static void scenario1_quorums() {
        title("Cenário 1: por que 3f + 1 — todos os pares de quóruns, enumerados");
        System.out.println("perigoso = par de quóruns cuja interseção cabe nos f faltosos (bizantino) ou é vazia (crash)");
        System.out.println();
        System.out.println("modelo          f   n   quórum   menor interseção   pares   perigosos   anda com f calados");
        for (int f = 1; f <= 2; f++) {
            row("crash (Raft)", f, 2 * f + 1, f + 1, false);
            row("bizantino", f, 3 * f, 2 * f, true);
            row("bizantino", f, 3 * f + 1, 2 * f, true);
            row("bizantino", f, 3 * f + 1, 2 * f + 1, true);
        }
        System.out.println();
        System.out.println("3f + 1 com quórum 2f + 1: dois quóruns quaisquer têm ≥ f + 1 nós em comum, logo ≥ 1 honesto,");
        System.out.println("e ainda dá para formar quórum com f réplicas caladas (3f + 1 − f = 2f + 1).");
    }

    static void row(String model, int f, int n, int q, boolean byz) {
        Quorums.Result r = Quorums.analyze(n, q, f, byz);
        System.out.printf("%-15s %d %3d %8d %18d %7d %11d   %s%n", model, f, n, q, r.minIntersection(), r.pairs(),
                r.dangerous(), r.liveWithFSilent() ? "sim" : "não");
    }

    // ------------------------------------------------------------------ 2
    static void scenario2_normalCase() {
        title("Cenário 2: um pedido no caso normal (n = 4, f = 1, 1 ms por mensagem)");
        Pbft p = new Pbft(base(4));
        p.trace(System.out::println);
        p.addClient(1, 0, 0);
        p.run(10 * MS);
        System.out.println();
        System.out.printf("cliente aceitou com f + 1 = 2 respostas iguais em %.1f ms%n", p.latenciesUs.get(0) / 1000.0);
        System.out.printf("mensagens: REQUEST %d (cliente → todas), PRE-PREPARE %d, PREPARE %d, COMMIT %d, REPLY %d → total %d%n",
                p.sent.get(Pbft.T.REQUEST), p.sent.get(Pbft.T.PRE_PREPARE), p.sent.get(Pbft.T.PREPARE),
                p.sent.get(Pbft.T.COMMIT), p.sent.get(Pbft.T.REPLY), p.sentTotal());
    }

    // ------------------------------------------------------------------ 3
    static void scenario3_cost() {
        title("Cenário 3: custo por operação × f (100 pedidos em sequência, 1 ms por mensagem)");
        System.out.println("PBFT medido no simulador; Raft e HotStuff básico contados pelo desenho das fases");
        System.out.println();
        System.out.println(" f   protocolo          nós   entre réplicas/op   recebidas pela réplica mais carregada/op   latência");
        for (int f = 1; f <= 4; f++) {
            int n = 3 * f + 1;
            Pbft p = new Pbft(base(n));
            p.addClient(100, 0, 0);
            p.run(Long.MAX_VALUE);
            long inter = p.sentTotal() - p.sent.get(Pbft.T.REQUEST) - p.sent.get(Pbft.T.REPLY);
            long maxRecv = 0;
            for (long x : p.received) maxRecv = Math.max(maxRecv, x);
            int rn = 2 * f + 1;
            System.out.printf("%2d   %-17s %4d   %17.0f   %40.0f   %5.1f ms%n", f, "Raft (crash)", rn, 2.0 * (rn - 1),
                    (double) (rn - 1), 4.0);
            System.out.printf("%2d   %-17s %4d   %17.0f   %40.0f   %5.1f ms%n", f, "PBFT (medido)", n, inter / 100.0,
                    maxRecv / 100.0, p.latenciesUs.get(50) / 1000.0);
            System.out.printf("%2d   %-17s %4d   %17.0f   %40.0f   %5.1f ms%n", f, "HotStuff básico", n, 7.0 * (n - 1),
                    3.0 * (n - 1), 9.0);
        }
        System.out.println();
        System.out.println("PBFT cresce com n²: todo backup fala com todos em PREPARE e COMMIT. HotStuff troca isso por");
        System.out.println("mais fases passando pelo líder (linear), pagando em latência; o Raft nem tenta tolerar mentira.");
    }

    // ------------------------------------------------------------------ 4
    static void scenario4_equivocation() {
        title("Cenário 4: primária que equivoca (manda A para uns e B para outros na seq 1)");
        System.out.println("n = 4, réplica 0 maliciosa na visão 0; 2 clientes (A = c0, B = c1); timeout 50 ms");
        System.out.println("enumera os 8 jeitos de dividir A/B entre os 3 backups × 4 jeitos de a primária votar COMMIT");
        System.out.println();
        int runs = 0, violations = 0, bothDone = 0, needVc = 0, seq1A = 0, seq1B = 0;
        long worst = 0;
        for (int mask = 0; mask < 8; mask++) {
            for (int votes = 0; votes < 4; votes++) {
                Pbft p = equivocationRun(mask << 1, votes, false, true);
                runs++;
                violations += p.safetyViolations;
                if (p.allDone()) bothDone++;
                if (p.maxViewInstalled > 0) needVc++;
                String s1 = p.honestExec.get(1);
                if (s1 != null && s1.startsWith("c0")) seq1A++;
                if (s1 != null && s1.startsWith("c1")) seq1B++;
                worst = Math.max(worst, Collections.max(p.completionsUs));
            }
        }
        System.out.printf("execuções: %d | violações de segurança: %d | os 2 clientes atendidos: %d%n", runs, violations, bothDone);
        System.out.printf("precisaram de troca de visão: %d | seq 1 ficou A em %d e B em %d | último cliente atendido em %.1f ms%n",
                needVc, seq1A, seq1B, worst / 1000.0);
        System.out.println();
        System.out.println("um caso por dentro: backup 1 recebe A, backups 2 e 3 recebem B, primária vota COMMIT nos dois");
        List<String> lines = new ArrayList<>();
        equivocationRun(0b1100, 3, false, true, lines::add);
        for (String l : lines) System.out.println("  " + l);
        System.out.println();
        System.out.println("e se as mensagens não fossem autenticadas? a primária forja PREPARE/COMMIT em nome dos outros backups");
        System.out.println("autenticação   divisões A/B   violações   mensagens forjadas descartadas");
        for (boolean auth : new boolean[]{true, false}) {
            int v = 0, divs = 0;
            long rej = 0;
            for (int mask = 0; mask < 8; mask++) {
                Pbft p = equivocationRun(mask << 1, 3, true, auth);
                divs++;
                v += p.safetyViolations > 0 ? 1 : 0;
                rej += p.rejectedAuth;
            }
            System.out.printf("%-13s %14d %11d %32d%n", auth ? "ligada" : "desligada", divs, v, rej);
        }
        System.out.println();
        System.out.println("contraste: protocolo de crash (n = 3, maioria = 2) com líder que equivoca");
        int div = 0;
        for (int mask = 0; mask < 4; mask++) {
            // líder manda A ou B a cada seguidor; cada seguidor responde ack; líder + 1 ack = maioria → "commit"
            String f1 = (mask & 1) == 1 ? "B" : "A", f2 = (mask & 2) == 2 ? "B" : "A";
            if (!f1.equals(f2)) div++;
            System.out.printf("  seguidor 1 aplica %s, seguidor 2 aplica %s%s%n", f1, f2, f1.equals(f2) ? "" : "  ← divergiram");
        }
        System.out.printf("divisões que deixam réplicas honestas divergentes: %d de 4 (no PBFT: 0 de 32)%n", div);
    }

    static Pbft equivocationRun(int mask, int votes, boolean forge, boolean auth) {
        return equivocationRun(mask, votes, forge, auth, null);
    }

    static Pbft equivocationRun(int mask, int votes, boolean forge, boolean auth, java.util.function.Consumer<String> tr) {
        Pbft.Options o = new Pbft.Options(4, MS, 0, 0, 0, 50 * MS, NONE, NONE, auth, 85);
        Pbft p = new Pbft(o);
        if (tr != null) p.trace(tr);
        Pbft.Replica bad = p.r[0];
        bad.kind = Pbft.Kind.EQUIVOCATE;
        bad.eqMask = mask;
        bad.eqVotes = votes;
        bad.forge = forge;
        p.addClient(1, 0, 0);
        p.addClient(1, 0, 100);
        p.run(2000 * MS);
        return p;
    }

    // ------------------------------------------------------------------ 5
    static void scenario5_liar() {
        title("Cenário 5: réplica que mente na resposta (protocolo certo, resultado errado ao cliente)");
        System.out.println("rede: 0,5 ms + exponencial de média 0,3 ms por mensagem; 4 clientes × 250 pedidos");
        System.out.println();
        System.out.println(" n   mentirosas   regra do cliente             pedidos   aceitou errado   p50 (ms)   p99 (ms)");
        liarRow(4, new int[]{3}, 0, "primeira resposta");
        liarRow(4, new int[]{3}, 2, "f + 1 = 2 iguais");
        liarRow(7, new int[]{5, 6}, 0, "primeira resposta");
        liarRow(7, new int[]{5, 6}, 2, "2 iguais (menos que f + 1)");
        liarRow(7, new int[]{5, 6}, 3, "f + 1 = 3 iguais");
        System.out.println();
        System.out.println("com f mentirosas combinando o mesmo valor errado, só f + 1 respostas iguais garantem uma honesta.");
    }

    static void liarRow(int n, int[] liars, int match, String rule) {
        Pbft p = new Pbft(jittered(n, 50 * MS, NONE, 0));
        for (int l : liars) p.r[l].kind = Pbft.Kind.LIAR;
        for (int c = 0; c < 4; c++) {
            Pbft.Client cl = p.addClient(250, 0, c * 100L);
            if (match > 0) cl.matchNeeded = match;
            // match = 0: o cliente avança com f + 1, mas o que se mede é a 1ª resposta que chegou
        }
        p.run(Long.MAX_VALUE);
        long wrong = match > 0 ? p.acceptedWrong : p.firstReplyWrong;
        List<Long> lat = match > 0 ? p.latenciesUs : p.firstReplyLatUs;
        System.out.printf("%2d   %10d   %-28s %7d   %14d   %8.2f   %8.2f%n", n, liars.length, rule, p.completed(), wrong,
                pct(lat, 0.50), pct(lat, 0.99));
    }

    // ------------------------------------------------------------------ 6
    static void scenario6_viewChange() {
        title("Cenário 6: troca de visão por timeout");
        System.out.println("checkpoint a cada 100 pedidos (sem ele, o NEW-VIEW reproporia o histórico inteiro)");
        System.out.println();
        System.out.println("a) n = 4, primária (r0) cai em t = 200 ms; 4 clientes; timeout 50 ms; rede com variação");
        Pbft a = new Pbft(jittered(4, 50 * MS, 100, 0));
        a.r[0].kind = Pbft.Kind.CRASH;
        a.r[0].crashAtUs = 200 * MS;
        for (int c = 0; c < 4; c++) a.addClient(NONE, 0, c * 100L);
        a.run(1000 * MS);
        vcReport(a);
        System.out.println();
        System.out.println("b) n = 7 (f = 2), r0 e r1 caem em t = 200 ms: a visão 1 também tem primária morta");
        Pbft b = new Pbft(jittered(7, 50 * MS, 100, 0));
        for (int i = 0; i < 2; i++) {
            b.r[i].kind = Pbft.Kind.CRASH;
            b.r[i].crashAtUs = 200 * MS;
        }
        for (int c = 0; c < 4; c++) b.addClient(NONE, 0, c * 100L);
        b.run(1000 * MS);
        vcReport(b);
        System.out.println();
        System.out.println("c) escolha do timeout: 1% das mensagens atrasa 30 ms; 2 s simulados; primária saudável × cai em 1 s");
        System.out.println("           primária saudável                                              |  primária cai em 1 s");
        System.out.println("timeout   VIEW-CHANGE iniciados   visão final   réplica-ms fora   pedidos   p99 (ms)  |  maior parada (ms)   pedidos");
        for (long t : new long[]{5, 10, 20, 50, 200}) {
            Pbft h = new Pbft(jittered(4, t * MS, 100, 0.01));
            for (int c = 0; c < 4; c++) h.addClient(NONE, 0, c * 100L);
            h.run(2000 * MS);
            Pbft k = new Pbft(jittered(4, t * MS, 100, 0.01));
            k.r[0].kind = Pbft.Kind.CRASH;
            k.r[0].crashAtUs = 1000 * MS;
            for (int c = 0; c < 4; c++) k.addClient(NONE, 0, c * 100L);
            k.run(2000 * MS);
            if (h.safetyViolations + k.safetyViolations > 0) System.out.println("VIOLAÇÃO DE SEGURANÇA");
            System.out.printf("%4d ms   %21d   %11d   %15.0f   %7d   %8.2f  |  %17.1f   %7d%n", t, h.viewChangesStarted,
                    h.maxViewInstalled, h.vcTimeUs() / 1000.0, h.completed(), pct(h.latenciesUs, 0.99), maxGap(k) / 1000.0, k.completed());
        }
    }

    static void vcReport(Pbft p) {
        System.out.printf("   pedidos atendidos: %d | maior parada entre respostas: %.1f ms | visão final: %d%n", p.completed(),
                maxGap(p) / 1000.0, p.maxViewInstalled);
        System.out.printf("   VIEW-CHANGE enviadas: %d | NEW-VIEW enviadas: %d | pior latência: %.1f ms | violações: %d%n",
                p.sent.get(Pbft.T.VIEW_CHANGE), p.sent.get(Pbft.T.NEW_VIEW), Collections.max(p.latenciesUs) / 1000.0,
                p.safetyViolations);
    }

    // ------------------------------------------------------------------ 7
    static void scenario7_checkpoint() {
        title("Cenário 7: checkpoint e coleta de lixo do log (n = 4, 4 clientes × 500 pedidos)");
        System.out.println("checkpoint estável = 2f + 1 CHECKPOINT iguais; janela de sequência L = 2K");
        System.out.println();
        System.out.println("K (intervalo)   mensagens guardadas (pico, 1 réplica)   CHECKPOINT enviadas   % do tráfego   tempo total (ms)");
        for (int k : new int[]{NONE, 500, 100, 50, 10, 2}) {
            Pbft p = new Pbft(jittered(4, 50 * MS, k, 0));
            for (int c = 0; c < 4; c++) p.addClient(500, 0, c * 100L);
            p.run(Long.MAX_VALUE);
            long ck = p.sent.get(Pbft.T.CHECKPOINT);
            System.out.printf("%-14s %38d %21d %13.1f%% %18.1f%n", k >= NONE ? "sem checkpoint" : String.valueOf(k),
                    p.maxStoredMsgs, ck, 100.0 * ck / p.sentTotal(), Collections.max(p.completionsUs) / 1000.0);
        }
        System.out.println();
        System.out.println("K pequeno = log curto e réplica atrasada se recupera de um ponto recente, mas mais mensagens; K = 2");
        System.out.println("também aperta a janela: a primária para de atribuir sequência até o checkpoint ficar estável.");
    }

    // ------------------------------------------------------------------ util
    static double pct(List<Long> xs, double p) {
        List<Long> s = new ArrayList<>(xs);
        Collections.sort(s);
        int i = (int) Math.ceil(p * s.size()) - 1;
        return s.get(Math.max(0, i)) / 1000.0;
    }

    static long maxGap(Pbft p) {
        List<Long> s = new ArrayList<>(p.completionsUs);
        Collections.sort(s);
        long g = 0;
        for (int i = 1; i < s.size(); i++) g = Math.max(g, s.get(i) - s.get(i - 1));
        return g;
    }
}
