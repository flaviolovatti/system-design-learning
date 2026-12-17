package systemdesign.storage.aries;

import static systemdesign.common.Console.title;

import java.util.Locale;

/**
 * WAL e recuperação ARIES: regra WAL, steal/force, as três fases, crash durante a recuperação,
 * checkpoints, group commit, páginas rasgadas, granularidade do log e arquivamento do WAL.
 *
 * <p>Tudo roda em memória e com semente fixa: a saída é a mesma a cada execução. Custos de disco
 * são premissas declaradas em cada cenário, não medições.
 */
public final class AriesDemo {

    private AriesDemo() {
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        policies();
        walkthrough();
        crashDuringRecovery();
        checkpoints();
        groupCommit();
        tornPages();
        logStyles();
        archiving();
    }

    // ------------------------------------------------------------------ 1
    static final int P1_PAGES = 12;
    static final int P1_CAP = 4;

    static Workload policyWorkload() {
        return Workload.generate(88, 300, P1_PAGES, 3, 10, 60, 7, 0, 0);
    }

    private static void policies() {
        title("1. Steal/no-steal × force/no-force: o que cada política exige da recuperação");
        Workload w = policyWorkload();
        int n = w.ops.size();
        int points = 40;
        System.out.printf("carga: 300 transferências (%d updates, %d commits, %d aborts), 3 abertas por vez,%n",
                w.updates(), w.count(Workload.T.COMMIT), w.count(Workload.T.ABORT));
        System.out.printf("12 páginas de 4 contas, buffer de %d páginas, escritor de fundo grava 1 página a cada 7 operações.%n", P1_CAP);
        System.out.printf("Crash em %d pontos espalhados pela carga; depois de recuperar, o banco tem de bater com o oráculo.%n%n", points);
        boolean[][] pol = {{false, true}, {false, false}, {true, true}, {true, false}};
        String[] names = {"no-steal / force", "no-steal / no-force", "steal / force", "steal / no-force"};
        String[] variants = {"nenhuma", "só undo", "só redo", "redo + undo"};
        System.out.printf("%-20s %9s %9s %9s %12s   crashes recuperados certo (de %d)%n", "política",
                "escritas", "no commit", "bloqueios", "commit (ms)", points);
        System.out.printf("%-20s %9s %9s %9s %12s   %-9s %-9s %-9s %-11s%n", "", "de página", "", "no buffer", "modelado",
                variants[0], variants[1], variants[2], variants[3]);
        for (int k = 0; k < 4; k++) {
            boolean steal = pol[k][0];
            boolean force = pol[k][1];
            Db full = new Db(P1_PAGES, P1_CAP, steal, force, true);
            w.run(full, n, false, 1);
            long commits = w.count(Workload.T.COMMIT) + w.count(Workload.T.ABORT);
            // premissas: 1 fsync de log por commit = 1 ms; cada página forçada no commit = 5 ms
            double commitMs = 1.0 + 5.0 * full.commitPageWrites / commits;
            int[] ok = new int[4];
            for (int v = 0; v < 4; v++) {
                for (int c = 1; c <= points; c++) {
                    int at = (int) ((long) c * n / (points + 1));
                    Db db = new Db(P1_PAGES, P1_CAP, steal, force, true);
                    w.run(db, at, false, 1);
                    Db after = db.crash();
                    if (v > 0) {
                        Recovery r = new Recovery(after);
                        r.doUndo = v == 1 || v == 3;
                        r.doRedo = v == 2 || v == 3;
                        r.run();
                    }
                    if (Workload.wrong(after, w.oracle(at)) == 0) {
                        ok[v]++;
                    }
                }
            }
            System.out.printf("%-20s %9d %9d %9d %12.2f   %-9d %-9d %-9d %-11d%n", names[k], full.pageWrites,
                    full.commitPageWrites, full.blockedEvictions, commitMs, ok[0], ok[1], ok[2], ok[3]);
        }
        // a regra WAL desligada
        int okNoWal = 0;
        int wrongSlots = 0;
        for (int c = 1; c <= points; c++) {
            int at = (int) ((long) c * n / (points + 1));
            Db db = new Db(P1_PAGES, P1_CAP, true, false, false);
            w.run(db, at, false, 1);
            Db after = db.crash();
            new Recovery(after).run();
            int bad = Workload.wrong(after, w.oracle(at));
            if (bad == 0) {
                okNoWal++;
            }
            wrongSlots += bad;
        }
        System.out.printf("%nsteal / no-force SEM a regra WAL (página vai ao disco antes do log dela), ARIES completo:%n");
        System.out.printf("  %d de %d crashes recuperados certo; %d contas erradas somando os outros%n", okNoWal, points, wrongSlots);
        System.out.println("  (a página tem uma mudança não confirmada cujo registro de log sumiu no crash: não há como desfazer)");
        System.out.println("premissas do custo de commit: 1 ms por fsync do log, 5 ms por página forçada; force escreve as páginas de uma vez.");
    }

    // ------------------------------------------------------------------ 2
    /** O roteiro pequeno que a página também simula: 4 páginas, 5 transações, um checkpoint, duas escritas de página. */
    static Db scripted(int upTo) {
        Db db = new Db(4, 8, true, false, true);
        Runnable[] steps = {
            () -> db.update(1, 1, 0, +100),   //  1 T1 põe 100 em P1.s0
            () -> db.update(1, 0, 0, -100),   //  2 T1 tira 100 de P0.s0
            () -> db.commit(1),               //  3 T1 confirma
            () -> db.writePage(0, db.pool.get(0)), //  4 escritor grava P0 (já confirmado)
            () -> db.update(2, 1, 1, -50),    //  5 T2 tira 50 de P1.s1
            () -> db.update(3, 2, 0, -30),    //  6 T3 tira 30 de P2.s0
            db::checkpoint,                   //  7 checkpoint fuzzy
            () -> db.update(2, 3, 0, +50),    //  8 T2 põe 50 em P3.s0
            () -> db.writePage(1, db.pool.get(1)), //  9 escritor grava P1 (steal: leva o -50 de T2)
            () -> db.update(3, 0, 1, +30),    // 10 T3 põe 30 em P0.s1
            () -> db.commit(3),               // 11 T3 confirma
            () -> db.update(4, 2, 1, -20),    // 12 T4 tira 20 de P2.s1
            () -> db.abort(4),                // 13 T4 aborta (CLR)
            () -> db.update(2, 0, 2, -10),    // 14 T2 tira 10 de P0.s2
            () -> db.update(2, 2, 2, +10),    // 15 T2 põe 10 em P2.s2
            () -> db.writePage(0, db.pool.get(0)), // 16 escritor grava P0 (força o log antes)
            () -> db.update(5, 3, 1, -5),     // 17 T5 tira 5 de P3.s1 (fica só na memória)
        };
        for (int i = 0; i < upTo; i++) {
            steps[i].run();
        }
        return db;
    }

    static final int SCRIPT_STEPS = 17;

    static int[][] scriptedExpected() {
        int[][] s = new int[4][Db.SLOTS];
        for (int[] p : s) {
            java.util.Arrays.fill(p, Db.INITIAL);
        }
        s[0][0] -= 100;
        s[1][0] += 100; // T1
        s[2][0] -= 30;
        s[0][1] += 30;  // T3
        return s;
    }

    private static String state(Db db, boolean diskOnly) {
        StringBuilder b = new StringBuilder();
        for (int p = 0; p < db.pages; p++) {
            b.append(String.format("  P%d", p));
            for (int s = 0; s < Db.SLOTS; s++) {
                b.append(String.format(" %5d", diskOnly ? db.disk[p][s] : db.value(p, s)));
            }
            b.append(String.format("   pageLSN=%d%n", diskOnly ? db.diskLsn[p] : (db.inPool(p) ? db.pool.get(p).pageLsn : db.diskLsn[p])));
        }
        return b.toString();
    }

    private static void walkthrough() {
        title("2. As três fases num roteiro pequeno (steal / no-force)");
        Db db = scripted(SCRIPT_STEPS);
        System.out.println("log completo antes do crash (LSN, tipo, transação, mudança):");
        for (Rec r : db.log) {
            String mark = r.lsn() <= db.flushedLsn ? "  " : "✗ ";
            System.out.println("  " + mark + r.show());
        }
        System.out.printf("flushedLSN = %d: o que tem ✗ estava só na memória e some no crash. mestre → checkpoint no LSN %d.%n%n",
                db.flushedLsn, db.master);
        Db after = db.crash();
        System.out.println("disco depois do crash:");
        System.out.print(state(after, true));
        int[][] exp = scriptedExpected();
        System.out.printf("contas diferentes do esperado antes de recuperar: %d%n%n", Workload.wrong(after, exp));
        Recovery r = new Recovery(after);
        r.verbose = true;
        r.run();
        for (String t : r.trace) {
            System.out.println(t);
        }
        System.out.printf("%nvencedoras: T1, T3 (T4 já tinha terminado o abort); perdedoras desfeitas: %s%n", r.losers);
        System.out.printf("redo: %d registros examinados, %d reaplicados, %d pulados pela DPT, %d pelo pageLSN; undo: %d CLRs%n",
                r.redoScanned, r.redoApplied, r.skipDpt, r.skipPageLsn, r.clrs);
        System.out.println("estado depois da recuperação:");
        System.out.print(state(after, false));
        System.out.printf("contas diferentes do esperado: %d (T5 nunca existiu para o disco: seu registro não foi gravado)%n",
                Workload.wrong(after, exp));
    }

    // ------------------------------------------------------------------ 3
    private static void crashDuringRecovery() {
        title("3. Crash durante a recuperação: CLRs e pageLSN tornam tudo idempotente");
        Workload w = Workload.generate(388, 400, 16, 6, 0, 0, 3, 0, 0);
        int at = pickCrashPoint(w);
        Db base = new Db(16, 6, true, false, true);
        w.run(base, at, false, 1);
        int[][] exp = w.oracle(at);
        Db crashed = base.crash();
        Recovery probe = new Recovery(crashed.crash());
        probe.run();
        long loserUpdates = probe.clrs;
        System.out.printf("carga de 400 transferências, 6 abertas por vez, crash na operação %d: %d perdedoras com %d updates para desfazer%n%n",
                at, probe.losers.size(), loserUpdates);

        System.out.printf("%-48s %8s %10s %14s%n", "como a recuperação roda", "CLRs", "contas", "dinheiro total");
        System.out.printf("%-48s %8s %10s %14s%n", "", "escritos", "erradas", "(deve ser fixo)");
        long expectedTotal = (long) 16 * Db.SLOTS * Db.INITIAL;
        // a) uma vez
        Db a = crashed.crash();
        Recovery ra = new Recovery(a);
        ra.run();
        row("ARIES, sem interrupção", ra.clrs, Workload.wrong(a, exp), total(a), expectedTotal);
        // b) crash depois de k CLRs, e de novo
        for (int k : new int[] {1, (int) loserUpdates / 2, (int) loserUpdates - 1}) {
            Db b = crashed.crash();
            Recovery r1 = new Recovery(b);
            r1.crashAfterClrs = k;
            try {
                r1.run();
            } catch (Recovery.Crash e) {
                // caiu no meio do undo
            }
            Db b2 = b.crash();
            Recovery r2 = new Recovery(b2);
            r2.run();
            row(String.format("ARIES, cai após %d CLRs e recupera de novo", k), r1.clrs + r2.clrs,
                    Workload.wrong(b2, exp), total(b2), expectedTotal);
        }
        // c) três recuperações seguidas, completas
        Db c = crashed.crash();
        long clrs3 = 0;
        for (int i = 0; i < 3; i++) {
            Recovery r = new Recovery(c);
            r.run();
            clrs3 += r.clrs;
            c.flushTo(c.lastLsn());
            c.flushAll();
            c = c.crash();
        }
        row("ARIES, recupera, cai, recupera… (3 vezes)", clrs3, Workload.wrong(c, exp), total(c), expectedTotal);
        // d) redo sem olhar pageLSN
        Db d = crashed.crash();
        Recovery rd = new Recovery(d);
        rd.checkPageLsn = false;
        rd.run();
        row("redo reaplica tudo desde o LSN 1 (sem pageLSN)", rd.clrs, Workload.wrong(d, exp), total(d), expectedTotal);
        // e) undo sem CLR, cai na metade
        Db e = crashed.crash();
        Recovery re1 = new Recovery(e);
        re1.writeClr = false;
        re1.crashAfterClrs = (int) loserUpdates / 2;
        try {
            re1.run();
        } catch (Recovery.Crash x) {
            // caiu
        }
        Db e2 = e.crash();
        Recovery re2 = new Recovery(e2);
        re2.writeClr = false;
        re2.run();
        row("undo sem CLR, cai na metade e recupera de novo", 0, Workload.wrong(e2, exp), total(e2), expectedTotal);
        System.out.println("\nCom ARIES, a soma de CLRs é sempre o número de updates das perdedoras: nada é desfeito duas vezes.");
    }

    /** O primeiro ponto, depois da metade da carga, com o maior número de updates em transações abertas. */
    static int pickCrashPoint(Workload w) {
        java.util.Map<Integer, Integer> open = new java.util.TreeMap<>();
        int best = -1;
        int bestUpd = -1;
        for (int i = 0; i < w.ops.size(); i++) {
            Workload.Op o = w.ops.get(i);
            switch (o.t()) {
                case UPD -> open.merge(o.tx(), 1, Integer::sum);
                case COMMIT, ABORT -> open.remove(o.tx());
                default -> {
                }
            }
            int u = open.values().stream().mapToInt(Integer::intValue).sum();
            if (i >= w.ops.size() / 2 && u > bestUpd) {
                bestUpd = u;
                best = i + 1;
            }
        }
        return best;
    }

    private static long total(Db db) {
        long t = 0;
        for (int p = 0; p < db.pages; p++) {
            for (int s = 0; s < Db.SLOTS; s++) {
                t += db.value(p, s);
            }
        }
        return t;
    }

    private static void row(String name, long clrs, int wrong, long total, long expected) {
        System.out.printf("%-48s %8d %10d %14s%n", name, clrs, wrong,
                total == expected ? String.format("%,d", total) : String.format("%,d (%+d)", total, total - expected));
    }

    // ------------------------------------------------------------------ 4
    private static void checkpoints() {
        title("4. Checkpoints: quanto log a recuperação precisa ler");
        System.out.println("carga: 10.000 transferências em 400 páginas, buffer de 64, 4 abertas por vez;");
        System.out.println("60% das transferências saem de 4 páginas quentes; checkpoint a cada 2.000 operações; crash 777 operações antes do fim.");
        System.out.println("premissa: escrever uma página = 5 ms (o checkpoint consistente para tudo enquanto escreve).\n");
        System.out.printf("%-34s %9s %9s %9s %9s %10s %10s%n", "variante", "análise", "redo", "redo", "páginas", "pausa máx.", "escritas");
        System.out.printf("%-34s %9s %9s %9s %9s %10s %10s%n", "", "lê", "examina", "reaplica", "lidas", "(ms)", "de página");
        String[] names = {"sem checkpoint, sem escritor", "consistente, sem escritor", "fuzzy, sem escritor",
            "fuzzy + escritor (1 pág./10 ops)", "fuzzy + escritor (1 pág./2 ops)"};
        int[] ckpt = {0, 2000, 2000, 2000, 2000};
        int[] flush = {0, 0, 0, 10, 2};
        boolean[] consistent = {false, true, false, false, false};
        for (int v = 0; v < names.length; v++) {
            Workload w = Workload.generate(4088, 10_000, 400, 4, 0, ckpt[v], flush[v], 4, 60);
            int at = w.ops.size() - 777;
            Db db = new Db(400, 64, true, false, true);
            long[] st = w.run(db, at, consistent[v], 1);
            long writes = db.pageWrites;
            Db after = db.crash();
            Recovery r = new Recovery(after);
            r.run();
            int bad = Workload.wrong(after, w.oracle(at));
            System.out.printf("%-34s %9d %9d %9d %9d %10d %10d%s%n", names[v], r.analysisScanned, r.redoScanned,
                    r.redoApplied, r.redoFetched, st[2] * 5, writes, bad == 0 ? "" : "  ERRO " + bad);
            if (v == 0) {
                System.out.printf("%-34s (log com %d registros; %d updates)%n", "", after.log.size(), w.updates());
            }
        }
        System.out.println("\nO checkpoint fuzzy encurta a análise, mas o redo começa no menor recLSN da DPT:");
        System.out.println("uma página quente que nunca sai do buffer segura esse ponto lá no começo do log.");
    }

    // ------------------------------------------------------------------ 5..8
    private static void groupCommit() {
        title("5. Group commit: um fsync para vários commits");
        Models.groupCommit();
    }

    private static void tornPages() {
        title("6. Página rasgada: full page writes × doublewrite buffer");
        Models.tornPages();
    }

    private static void logStyles() {
        title("7. Log físico × lógico × fisiológico");
        Models.logStyles();
    }

    private static void archiving() {
        title("8. Arquivamento do WAL: o log também é o backup e a réplica");
        Models.archiving();
    }
}
