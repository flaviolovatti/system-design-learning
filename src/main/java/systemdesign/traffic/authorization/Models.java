package systemdesign.traffic.authorization;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RBAC (cenário 2) e ABAC (cenário 3), com domínios sintéticos de semente fixa.
 */
final class Models {

    // ------------------------------------------------------------------ RBAC

    static final String[] ROLES = {"leitor", "editor", "admin"};
    /** Ações liberadas por papel; com hierarquia, cada papel herda as do anterior. */
    static final String[][] ACTIONS = {{"ler"}, {"ler", "comentar", "escrever"}, {"ler", "comentar", "escrever", "compartilhar", "apagar"}};

    /** Um vínculo verdadeiro: usuário com papel num projeto inteiro (folder = -1) ou numa pasta só. */
    record Membership(int user, int project, int folder, int role) {
    }

    static final int PROJECTS = 40, FOLDERS_PER_PROJECT = 10, RBAC_USERS = 400;

    static List<Membership> memberships(int seed) {
        Rng r = new Rng(seed);
        List<Membership> out = new ArrayList<>();
        for (int u = 0; u < RBAC_USERS; u++) {
            int n = 1 + r.nextInt(3);
            List<Integer> used = new ArrayList<>();
            for (int k = 0; k < n; k++) {
                int p;
                do p = r.nextInt(PROJECTS); while (used.contains(p));
                used.add(p);
                double x = r.next();
                int role = x < 0.6 ? 0 : x < 0.9 ? 1 : 2;
                int folder = r.chance(0.25) ? r.nextInt(FOLDERS_PER_PROJECT) : -1;
                out.add(new Membership(u, p, folder, role));
            }
        }
        return out;
    }

    record RbacRow(String model, int roles, int assignments, int permEntries, long granted, long needed, boolean exact) {
    }

    /** Acessos (usuário, pasta, ação) que cada modelo libera, comparados com os necessários. */
    static List<RbacRow> rbac(List<Membership> ms) {
        long needed = 0;
        for (Membership m : ms) needed += (long) ACTIONS[m.role()].length * (m.folder() < 0 ? FOLDERS_PER_PROJECT : 1);
        List<RbacRow> rows = new ArrayList<>();
        // 1) papéis globais: cada pessoa recebe o maior papel que tem em qualquer projeto, valendo em todos
        int[] maxRole = new int[RBAC_USERS];
        java.util.Arrays.fill(maxRole, -1);
        for (Membership m : ms) maxRole[m.user()] = Math.max(maxRole[m.user()], m.role());
        long gGlobal = 0;
        for (int u = 0; u < RBAC_USERS; u++) if (maxRole[u] >= 0) gGlobal += (long) ACTIONS[maxRole[u]].length * PROJECTS * FOLDERS_PER_PROJECT;
        rows.add(new RbacRow("papéis globais (3)", 3, RBAC_USERS, 9, gGlobal, needed, false));
        // 2) papel por projeto: quem tem papel numa pasta só recebe o projeto inteiro
        long gProj = 0;
        for (Membership m : ms) gProj += (long) ACTIONS[m.role()].length * FOLDERS_PER_PROJECT;
        rows.add(new RbacRow("papel por projeto", 3 * PROJECTS, ms.size(), 9 * PROJECTS, gProj, needed, false));
        // 3) papel por projeto e por pasta: exato, mas os papéis explodem
        rows.add(new RbacRow("papel por projeto e por pasta", 3 * (PROJECTS + PROJECTS * FOLDERS_PER_PROJECT), ms.size(),
                9 * (PROJECTS + PROJECTS * FOLDERS_PER_PROJECT), needed, needed, true));
        // 4) com hierarquia de papéis (admin ⊇ editor ⊇ leitor): mesmas atribuições, menos entradas de permissão
        rows.add(new RbacRow("por pasta + hierarquia", 3 * (PROJECTS + PROJECTS * FOLDERS_PER_PROJECT), ms.size(),
                5 * (PROJECTS + PROJECTS * FOLDERS_PER_PROJECT), needed, needed, true));
        return rows;
    }

    // ------------------------------------------------------------------ ABAC

    static final String[] CLASSES = {"pública", "interna", "confidencial"};
    static final String[] ACTS = {"ler", "escrever", "apagar"};

    record User(int id, int dept, int clearance, boolean contractor) {
    }

    record Doc(int id, int dept, int cls, int owner) {
    }

    record Ctx(boolean corpNetwork, int hour) {
    }

    record Policy(String id, boolean forbid, String text) {
    }

    static final List<Policy> POLICIES = List.of(
            new Policy("F1", true, "forbid se usuário terceirizado e doc confidencial"),
            new Policy("F2", true, "forbid se rede externa e doc confidencial"),
            new Policy("F3", true, "forbid apagar fora das 8h–20h"),
            new Policy("P1", false, "permit ler se doc pública"),
            new Policy("P2", false, "permit ler se mesmo departamento e nível ≥ classificação"),
            new Policy("P3", false, "permit ler, escrever e apagar se dono do doc"));

    /** Se a política casa com a requisição (sem decidir ainda permit/forbid). */
    static boolean matches(String id, User u, Doc d, String act, Ctx c) {
        return switch (id) {
            case "F1" -> u.contractor() && d.cls() == 2;
            case "F2" -> !c.corpNetwork() && d.cls() == 2;
            case "F3" -> act.equals("apagar") && (c.hour() < 8 || c.hour() >= 20);
            case "P1" -> act.equals("ler") && d.cls() == 0;
            case "P2" -> act.equals("ler") && u.dept() == d.dept() && u.clearance() >= d.cls();
            case "P3" -> u.id() == d.owner();
            case "P4" -> act.equals("ler") && d.cls() == 1 && u.dept() / 2 == d.dept() / 2;
            default -> false;
        };
    }

    record Decision(boolean allowed, String by, int evaluated) {
    }

    /** Avaliação estilo Cedar: forbid vence permit; sem nenhum permit, nega. */
    static Decision decide(List<Policy> ps, User u, Doc d, String act, Ctx c) {
        String permit = null, forbid = null;
        int n = 0;
        for (Policy p : ps) {
            n++;
            if (matches(p.id(), u, d, act, c)) {
                if (p.forbid() && forbid == null) forbid = p.id();
                if (!p.forbid() && permit == null) permit = p.id();
            }
        }
        if (forbid != null) return new Decision(false, forbid, n);
        if (permit != null) return new Decision(true, permit, n);
        return new Decision(false, "padrão (nega)", n);
    }

    static final int ABAC_USERS = 400, ABAC_DOCS = 2000;

    static List<User> abacUsers(Rng r) {
        List<User> out = new ArrayList<>();
        for (int i = 0; i < ABAC_USERS; i++) out.add(new User(i, r.nextInt(6), r.nextInt(3), r.chance(0.10)));
        return out;
    }

    static List<Doc> abacDocs(Rng r) {
        List<Doc> out = new ArrayList<>();
        for (int i = 0; i < ABAC_DOCS; i++) {
            double x = r.next();
            out.add(new Doc(i, r.nextInt(6), x < 0.2 ? 0 : x < 0.8 ? 1 : 2, r.nextInt(ABAC_USERS)));
        }
        return out;
    }

    static Map<String, Integer> tally(List<String> keys) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String k : keys) m.merge(k, 1, Integer::sum);
        return m;
    }
}
