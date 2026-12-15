package systemdesign.storage.mvcc;

import static systemdesign.common.Console.title;

import systemdesign.storage.mvcc.Db.Level;
import systemdesign.storage.mvcc.Db.Result;
import systemdesign.storage.mvcc.Db.Tx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Demo de MVCC e níveis de isolamento em 7 cenários.
 * Acompanhe a saída junto com docs/storage/21-mvcc-isolation.html.
 *
 * As transações são intercaladas à mão, passo a passo, para a concorrência ser reproduzível:
 * "T1 lê, T2 escreve, T1 lê de novo" acontece sempre na mesma ordem.
 */
public class MvccDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_versions();
        scenario2_dirtyRead();
        scenario3_nonRepeatableAndPhantom();
        scenario4_lostUpdate();
        scenario5_writeSkew();
        scenario6_matrix();
        scenario7_vacuum();
    }

    /** UPDATE cria versão nova; cada transação enxerga as versões do seu snapshot. */
    static void scenario1_versions() {
        title("Cenário 1 — Versões e snapshots: conta:ana começa com 100");
        Db db = new Db();
        db.seed("conta:ana", "100");
        Tx t1 = db.begin(Level.REPEATABLE_READ);
        System.out.printf("  T%d (REPEATABLE READ) lê conta:ana = %s   ← tira o snapshot aqui%n", t1.xid(), t1.read("conta:ana"));
        Tx t2 = db.begin(Level.READ_COMMITTED);
        t2.write("conta:ana", "80");
        t2.commit();
        System.out.printf("  T%d grava 80 e faz commit%n", t2.xid());
        Tx t3 = db.begin(Level.READ_COMMITTED);
        t3.write("conta:ana", "50");
        t3.commit();
        System.out.printf("  T%d grava 50 e faz commit%n", t3.xid());
        Tx t4 = db.begin(Level.READ_COMMITTED);
        System.out.println();
        System.out.println("  versões de conta:ana no disco (nada foi sobrescrito):");
        System.out.printf("    %-8s %6s %6s   %-22s %-22s%n", "valor", "xmin", "xmax", "visível para T" + t1.xid() + "?", "visível para T" + t4.xid() + "?");
        Db.Snapshot s1 = t1.snapshot, s4 = db.takeSnapshot(t4.xid());
        for (Db.Version v : db.chain("conta:ana")) {
            System.out.printf("    %-8s %6d %6s   %-22s %-22s%n", v.value, v.xmin, v.xmax == 0 ? "—" : String.valueOf(v.xmax),
                    db.visible(v, s1, t1.xid()) ? "sim" : "não", db.visible(v, s4, t4.xid()) ? "sim" : "não");
        }
        System.out.printf("  T%d lê de novo: %s · T%d (nova) lê: %s%n", t1.xid(), t1.read("conta:ana"), t4.xid(), t4.read("conta:ana"));
        t1.commit();
        t4.commit();
        System.out.println("  » Uma versão é visível se quem a criou (xmin) é visível no snapshot e quem a substituiu (xmax) não é.");
        System.out.println("  » T" + t1.xid() + " continua vendo 100 enquanto existir: leitores não bloqueiam escritores, e vice-versa.");
    }

    /** RU deixa ler o que nunca existiu; com MVCC, RC já lê só versões com commit. */
    static void scenario2_dirtyRead() {
        title("Cenário 2 — Dirty read: T1 grava 50 sem commit e depois desiste");
        for (Level level : List.of(Level.READ_UNCOMMITTED, Level.READ_COMMITTED)) {
            Db db = new Db();
            db.seed("conta:ana", "100");
            Tx t1 = db.begin(Level.READ_COMMITTED);
            t1.write("conta:ana", "50");
            Tx t2 = db.begin(level);
            String during = t2.read("conta:ana");
            t1.abort();
            String after = t2.read("conta:ana");
            t2.commit();
            System.out.printf("  %-17s T2 lê %s durante · T1 dá ROLLBACK · T2 lê %s%s%n", level, during, after,
                    !during.equals("100") ? "   ← leu um valor que nunca existiu" : "");
        }
        System.out.println("  » No MVCC, uma versão sem commit só é visível para quem a criou. O Postgres nem oferece READ UNCOMMITTED de verdade.");
    }

    /** RC tira snapshot novo a cada comando; RR, um só. */
    static void scenario3_nonRepeatableAndPhantom() {
        title("Cenário 3 — Non-repeatable read e fantasma: a mesma consulta, duas vezes na mesma transação");
        for (Level level : List.of(Level.READ_COMMITTED, Level.REPEATABLE_READ)) {
            Db db = new Db();
            db.seed("conta:ana", "300");
            db.seed("conta:bia", "200");
            Tx t1 = db.begin(level);
            String r1 = t1.read("conta:ana");
            int n1 = t1.scan("conta:").size();
            Tx t2 = db.begin(Level.READ_COMMITTED);
            t2.write("conta:ana", "120");
            t2.write("conta:caio", "500");          // INSERT de uma conta nova
            t2.commit();
            String r2 = t1.read("conta:ana");
            int n2 = t1.scan("conta:").size();
            t1.commit();
            System.out.printf("  %-16s saldo da ana: %s → %s %-22s · contas: %d → %d %s%n", level, r1, r2,
                    r1.equals(r2) ? "" : "(non-repeatable read)", n1, n2, n1 == n2 ? "" : "(fantasma)");
        }
        System.out.println("  » Em READ COMMITTED, cada comando vê os commits feitos até ali: um relatório pode somar números de momentos diferentes.");
        System.out.println("  » Em REPEATABLE READ, a transação inteira lê de um snapshot só. No Postgres, isso também evita fantasmas.");
    }

    /** O clássico ler-modificar-gravar: 10 clientes somam 1 ao mesmo contador ao mesmo tempo. */
    static void scenario4_lostUpdate() {
        title("Cenário 4 — Lost update: 10 clientes somam 1 a um contador que vale 100, intercalados");
        System.out.printf("  %-50s %8s %12s %10s%n", "estratégia", "final", "retentativas", "rodadas");
        record Strategy(String name, Level level, String mode) {
        }
        for (Strategy s : List.of(
                new Strategy("READ COMMITTED: SELECT, depois UPDATE v = lido+1", Level.READ_COMMITTED, "read-write"),
                new Strategy("REPEATABLE READ: idem, refaz se der erro", Level.REPEATABLE_READ, "read-write"),
                new Strategy("READ COMMITTED: UPDATE v = v + 1", Level.READ_COMMITTED, "atomic"),
                new Strategy("READ COMMITTED: SELECT ... FOR UPDATE", Level.READ_COMMITTED, "for-update"))) {
            int[] r = runCounter(10, s.level(), s.mode());
            System.out.printf("  %-50s %8d %12d %10d%s%n", s.name(), r[0], r[1], r[2], r[0] != 110 ? "   ← perdeu " + (110 - r[0]) + " somas" : "");
        }
        System.out.println("  » Em READ COMMITTED, o segundo UPDATE espera o lock do primeiro e depois grava o valor calculado com a leitura velha.");
        System.out.println("  » REPEATABLE READ detecta (first-updater-wins) e aborta: a aplicação PRECISA refazer a transação.");
        System.out.println("  » As saídas sem erro: deixar o banco calcular (v = v + 1) ou travar a linha antes de ler (FOR UPDATE).");
    }

    /** Dois médicos de plantão; a regra é ter pelo menos um. Cada um confere e sai. */
    static void scenario5_writeSkew() {
        title("Cenário 5 — Write skew: Alice e Bob estão de plantão; a regra é ter pelo menos 1. Os dois pedem para sair ao mesmo tempo");
        for (String variant : List.of("REPEATABLE READ", "SERIALIZABLE", "SERIALIZABLE + refazer", "READ COMMITTED + FOR UPDATE")) {
            Db db = new Db();
            db.seed("medico:alice", "plantão");
            db.seed("medico:bob", "plantão");
            Level level = variant.startsWith("SERIALIZABLE") ? Level.SERIALIZABLE : variant.startsWith("READ COMMITTED") ? Level.READ_COMMITTED : Level.REPEATABLE_READ;
            boolean forUpdate = variant.contains("FOR UPDATE");
            Tx t1 = db.begin(level), t2 = db.begin(level);
            List<String> log = new ArrayList<>();
            if (forUpdate) {
                t1.lockForUpdate("medico:alice");
                t1.lockForUpdate("medico:bob");
                Result b = t2.lockForUpdate("medico:alice");
                log.add("T2 " + b.message());
            }
            long c1 = onCall(t1);
            long c2first = forUpdate ? -1 : onCall(t2);          // os dois contam antes de qualquer um gravar
            if (!forUpdate) log.add("os dois contam: T1 vê " + c1 + ", T2 vê " + c2first + " de plantão");
            if (c1 >= 2) t1.write("medico:alice", "folga");
            if (!forUpdate && c2first >= 2) t2.write("medico:bob", "folga");
            Result r1 = t1.commit();
            if (forUpdate) {                                 // T1 soltou os locks: T2 trava e conta de novo
                t2.lockForUpdate("medico:alice");
                t2.lockForUpdate("medico:bob");
                long c2 = onCall(t2);
                log.add("T1 faz commit; T2 pega os locks e conta " + c2);
                if (c2 >= 2) t2.write("medico:bob", "folga");
                else log.add("T2 recusa: Bob fica");
            }
            Result r2 = t2.commit();
            log.add("commit T1: " + (r1.ok_() ? "ok" : "ERRO") + " · commit T2: " + (r2.ok_() ? "ok" : "ERRO: " + r2.message()));
            if (!r2.ok_() && variant.endsWith("refazer")) {
                Tx t3 = db.begin(level);
                long c3 = onCall(t3);
                log.add("Bob refaz como T" + t3.xid() + ": conta " + c3 + " → recusa");
                if (c3 >= 2) t3.write("medico:bob", "folga");
                t3.commit();
            }
            long finalOnCall = db.keys("medico:").stream().filter(k -> "plantão".equals(db.committedValue(k))).count();
            System.out.printf("  %-28s de plantão no fim: %d%s%n", variant, finalOnCall, finalOnCall == 0 ? "   ← a regra foi violada" : "");
            log.forEach(l -> System.out.println("      " + l));
        }
        System.out.println("  » Cada transação mudou uma linha DIFERENTE: não há conflito de escrita, e snapshot isolation deixa as duas passarem.");
        System.out.println("  » O erro está na combinação: cada uma decidiu com base no que a outra estava mudando. Só SERIALIZABLE enxerga isso.");
    }

    /** As anomalias × os níveis, rodando cada roteiro em cada nível. */
    static void scenario6_matrix() {
        title("Cenário 6 — Cada anomalia em cada nível (o mesmo roteiro, rodado 4 vezes)");
        Map<String, Function<Level, Boolean>> scripts = new LinkedHashMap<>();
        scripts.put("dirty read", MvccDemo::dirtyRead);
        scripts.put("non-repeatable read", MvccDemo::nonRepeatable);
        scripts.put("fantasma", MvccDemo::phantom);
        scripts.put("lost update", l -> runCounter(2, l, "read-write")[0] != 102);
        scripts.put("write skew", MvccDemo::writeSkew);
        System.out.printf("  %-22s", "");
        for (Level l : Level.values()) System.out.printf("%18s", l);
        System.out.println();
        for (Map.Entry<String, Function<Level, Boolean>> e : scripts.entrySet()) {
            System.out.printf("  %-22s", e.getKey());
            for (Level l : Level.values()) System.out.printf("%18s", e.getValue().apply(l) ? "OCORRE" : "evitada");
            System.out.println();
        }
        System.out.println("  » 'evitada' em lost update no REPEATABLE READ e SERIALIZABLE = a segunda transação recebe erro e precisa ser refeita.");
        System.out.println("  » Esta é a tabela do Postgres. No padrão SQL, REPEATABLE READ pode ter fantasma; no MySQL InnoDB, RR é diferente (ver página).");
    }

    /** Versões antigas ficam no disco até o vacuum, e uma transação longa impede o vacuum. */
    static void scenario7_vacuum() {
        title("Cenário 7 — O custo: versões mortas e vacuum (10 linhas, 1.000 UPDATEs em cada)");
        System.out.printf("  %-40s %12s %14s %12s%n", "", "versões", "vacuum remove", "sobram");
        for (boolean longTx : new boolean[]{false, true}) {
            Db db = new Db();
            for (int i = 0; i < 10; i++) db.seed("linha:" + i, "0");
            Tx old = null;
            if (longTx) {
                old = db.begin(Level.REPEATABLE_READ);
                old.read("linha:0");                             // tira o snapshot e fica aberta
            }
            for (int u = 1; u <= 1000; u++) {
                for (int i = 0; i < 10; i++) {
                    Tx t = db.begin(Level.READ_COMMITTED);
                    t.write("linha:" + i, String.valueOf(u));
                    t.commit();
                }
            }
            long total = db.totalVersions();
            int removed = db.vacuum();
            System.out.printf("  %-40s %12s %14s %12s%n", longTx ? "com uma transação aberta desde o início" : "sem transação longa", fmt(total), fmt(removed), fmt(db.totalVersions()));
            if (longTx) {
                old.commit();
                int later = db.vacuum();
                System.out.printf("  %-40s %12s %14s %12s%n", "  … depois que ela faz commit", fmt(db.totalVersions() + later), fmt(later), fmt(db.totalVersions()));
            }
        }
        System.out.println("  » Cada UPDATE deixa a versão anterior no disco. O vacuum só pode apagar o que nenhum snapshot aberto ainda enxerga.");
        System.out.println("  » Uma transação esquecida aberta (um BEGIN num console, um job travado) faz a tabela inchar sem limite.");
    }

    // ---------- roteiros ----------

    static long onCall(Tx t) {
        return t.scan("medico:").values().stream().filter("plantão"::equals).count();
    }

    static boolean dirtyRead(Level level) {
        Db db = new Db();
        db.seed("conta:ana", "100");
        Tx t1 = db.begin(Level.READ_COMMITTED);
        t1.write("conta:ana", "50");
        Tx t2 = db.begin(level);
        boolean dirty = !"100".equals(t2.read("conta:ana"));
        t1.abort();
        t2.commit();
        return dirty;
    }

    static boolean nonRepeatable(Level level) {
        Db db = new Db();
        db.seed("conta:ana", "300");
        Tx t1 = db.begin(level);
        String a = t1.read("conta:ana");
        Tx t2 = db.begin(Level.READ_COMMITTED);
        t2.write("conta:ana", "120");
        t2.commit();
        String b = t1.read("conta:ana");
        t1.commit();
        return !a.equals(b);
    }

    static boolean phantom(Level level) {
        Db db = new Db();
        db.seed("conta:ana", "300");
        Tx t1 = db.begin(level);
        int a = t1.scan("conta:").size();
        Tx t2 = db.begin(Level.READ_COMMITTED);
        t2.write("conta:caio", "500");
        t2.commit();
        int b = t1.scan("conta:").size();
        t1.commit();
        return a != b;
    }

    static boolean writeSkew(Level level) {
        Db db = new Db();
        db.seed("medico:alice", "plantão");
        db.seed("medico:bob", "plantão");
        Tx t1 = db.begin(level), t2 = db.begin(level);
        long c1 = onCall(t1), c2 = onCall(t2);                  // os dois conferem a regra antes de gravar
        if (c1 >= 2) t1.write("medico:alice", "folga");
        if (c2 >= 2) t2.write("medico:bob", "folga");
        t1.commit();
        t2.commit();
        return db.keys("medico:").stream().noneMatch(k -> "plantão".equals(db.committedValue(k)));
    }

    /**
     * n clientes, cada um: BEGIN; lê; grava lido+1; COMMIT. Um passo de cada cliente por rodada (round-robin).
     * Bloqueado espera; erro de serialização recomeça a transação. Devolve {valor final, retentativas, rodadas}.
     */
    static int[] runCounter(int n, Level level, String mode) {
        Db db = new Db();
        db.seed("contador", "100");
        Tx[] tx = new Tx[n];
        int[] phase = new int[n], read = new int[n];
        int retries = 0, rounds = 0, done = 0;
        while (done < n && rounds < 10_000) {
            rounds++;
            for (int c = 0; c < n; c++) {
                if (phase[c] == 3) continue;
                if (phase[c] == 0) {
                    tx[c] = db.begin(level);
                    if (mode.equals("for-update")) {
                        Result r = tx[c].lockForUpdate("contador");
                        if (r.kind() == Result.Kind.BLOCKED) { phase[c] = 4; continue; }   // espera o lock com a transação aberta
                    }
                    read[c] = Integer.parseInt(tx[c].read("contador"));
                    phase[c] = 1;
                } else if (phase[c] == 4) {                          // ainda esperando o FOR UPDATE
                    Result r = tx[c].lockForUpdate("contador");
                    if (r.kind() == Result.Kind.BLOCKED) continue;
                    read[c] = Integer.parseInt(tx[c].read("contador"));
                    phase[c] = 1;
                } else if (phase[c] == 1) {
                    Result r = mode.equals("atomic") ? tx[c].increment("contador", 1) : tx[c].write("contador", String.valueOf(read[c] + 1));
                    if (r.kind() == Result.Kind.BLOCKED) continue;
                    if (r.kind() == Result.Kind.SERIALIZATION_FAILURE) { retries++; phase[c] = 0; continue; }
                    phase[c] = 2;
                } else if (phase[c] == 2) {
                    Result r = tx[c].commit();
                    if (!r.ok_()) { retries++; phase[c] = 0; continue; }
                    phase[c] = 3;
                    done++;
                }
            }
        }
        return new int[]{Integer.parseInt(db.committedValue("contador")), retries, rounds};
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
