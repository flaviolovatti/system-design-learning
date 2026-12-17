package systemdesign.traffic.authorization;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Demo de autorização em 8 cenários: RBAC × ABAC × ReBAC (estilo Zanzibar).
 * Acompanhe a saída junto com docs/traffic/94-authorization-zanzibar.html.
 *
 * Tudo em memória, com sementes fixas e premissas declaradas em cada cenário: a saída é a mesma em toda execução.
 */
public class AuthorizationDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_checkTrace();
        scenario2_rbacExplosion();
        scenario3_abac();
        scenario4_checkAtScale();
        scenario5_listing();
        scenario6_newEnemy();
        scenario7_hotSpots();
        scenario8_placement();
    }

    // ------------------------------------------------------------------ 1

    /** As tuplas do cenário 1 (as mesmas do simulador da página). */
    static final List<String> SMALL = List.of(
            "group:infra#member@user:bruno",
            "group:eng#member@user:ana",
            "group:eng#member@group:infra#member",
            "group:fin#member@user:carla",
            "org:acme#member@group:eng#member",
            "org:acme#member@group:fin#member",
            "folder:raiz#viewer@org:acme#member",
            "folder:produto#parent@folder:raiz",
            "folder:produto#editor@group:eng#member",
            "folder:financas#viewer@group:fin#member",
            "doc:roadmap#parent@folder:produto",
            "doc:roadmap#owner@user:eva",
            "doc:orcamento#parent@folder:financas",
            "doc:orcamento#viewer@user:ana",
            "doc:salarios#parent@folder:financas",
            "doc:salarios#blocked@user:carla");

    static void scenario1_checkTrace() {
        title("Cenário 1 — Check e Expand no estilo Zanzibar: tuplas, reescritas e o caminho de cada resposta");
        Rebac.Store st = new Rebac.Store();
        for (String t : SMALL) st.write(t);
        System.out.println("  esquema (reescritas):");
        System.out.println("    doc.viewer    = (this ∪ editor ∪ parent→viewer) − blocked");
        System.out.println("    doc.editor    = this ∪ owner ∪ parent→editor");
        System.out.println("    folder.viewer = this ∪ editor ∪ parent→viewer      folder.editor = this ∪ owner ∪ parent→editor");
        System.out.println("    group.member  = this (sujeito pode ser user:x ou group:y#member)");
        System.out.printf("  %d tuplas:%n", st.size(st.now()));
        for (String t : SMALL) System.out.println("    " + t);
        Rebac.Engine e = new Rebac.Engine(st);
        e.tracing = true;
        String[][] qs = {
                {"doc:roadmap", "viewer", "user:bruno"},
                {"doc:roadmap", "editor", "user:carla"},
                {"doc:roadmap", "viewer", "user:carla"},
                {"doc:salarios", "viewer", "user:carla"},
                {"doc:orcamento", "viewer", "user:ana"},
                {"doc:roadmap", "viewer", "user:davi"},
        };
        System.out.printf("%n  %-44s %-9s %8s %10s %12s%n", "pergunta", "resposta", "leituras", "checks", "profundidade");
        List<Rebac.Result> res = new ArrayList<>();
        for (String[] q : qs) {
            Rebac.Result r = e.check(q[0], q[1], q[2], st.now());
            res.add(r);
            System.out.printf("  %-44s %-9s %8d %10d %12d%n", q[0] + "#" + q[1] + "@" + q[2], r.allowed() ? "sim" : "não", r.reads(), r.dispatches(), r.maxDepth());
        }
        System.out.println("\n  caminho de doc:roadmap#viewer@user:bruno (✓ = verdadeiro, ✗ = falso, na ordem em que o motor perguntou):");
        printTrace(res.get(0).trace());
        System.out.println("\n  caminho de doc:salarios#viewer@user:carla (a exclusão derruba a herança):");
        printTrace(res.get(3).trace());

        Rebac.Engine.Node n = e.expand("doc:roadmap", "viewer", st.now());
        Set<String> us = Rebac.Engine.users(n);
        System.out.printf("%n  Expand(doc:roadmap#viewer): %d leituras → %s%n", e.expandReads, us);
        System.out.println("  » Ninguém deu acesso ao bruno no roadmap: ele herda de 4 relações (infra ⊂ eng, eng edita a pasta produto, editor ⊂ viewer).");
        System.out.println("    A resposta \"não\" é a mais cara: o motor precisa esgotar todos os caminhos antes de negar.");
    }

    static void printTrace(List<Rebac.Step> trace) {
        for (Rebac.Step s : trace) {
            System.out.printf("    %s%s %s%n", "  ".repeat(s.depth() - 1), s.what(), s.result() ? "✓" : "✗");
        }
    }

    // ------------------------------------------------------------------ 2
    static void scenario2_rbacExplosion() {
        title("Cenário 2 — RBAC: papéis globais dão acesso demais; papéis por recurso explodem");
        List<Models.Membership> ms = Models.memberships(94);
        long folderScoped = ms.stream().filter(m -> m.folder() >= 0).count();
        System.out.printf("  %d pessoas, %d projetos × %d pastas, %d vínculos reais (papel num projeto: %d; numa pasta só: %d)%n",
                Models.RBAC_USERS, Models.PROJECTS, Models.FOLDERS_PER_PROJECT, ms.size(), ms.size() - folderScoped, folderScoped);
        System.out.println("  papéis: leitor {ler} · editor {ler, comentar, escrever} · admin {+ compartilhar, apagar}");
        System.out.printf("%n  %-34s %8s %12s %14s %16s %13s%n", "modelo", "papéis", "atribuições", "permissões", "acessos dados", "a mais");
        List<Models.RbacRow> rows = Models.rbac(ms);
        for (Models.RbacRow r : rows) {
            System.out.printf("  %-34s %,8d %,12d %,14d %,16d %12.1f%%%n", r.model(), r.roles(), r.assignments(), r.permEntries(), r.granted(),
                    pct(r.granted() - r.needed(), r.granted()));
        }
        System.out.printf("  %-34s %8s %,12d %14s %,16d %12.1f%%%n", "ReBAC (tuplas + 3 relações)", "—", ms.size(), "3 reescritas", rows.get(2).needed(), 0.0);
        System.out.println("  (acessos = trios pessoa × pasta × ação liberados; \"a mais\" = liberados e não necessários)");
        System.out.println("  » Com 3 papéis globais, quem é admin de 1 projeto vira admin dos 40: quase todo acesso dado é desnecessário.");
        System.out.println("    Para ser exato, o RBAC precisa de um papel por recurso (\"editor-proj-17-pasta-3\"): 1.320 papéis para 3 conceitos.");
        System.out.println("    O ReBAC guarda o mesmo vínculo como uma tupla (folder:p17/3#editor@user:u042) e o esquema diz o resto.");
    }

    // ------------------------------------------------------------------ 3
    static void scenario3_abac() {
        title("Cenário 3 — ABAC: políticas sobre atributos e contexto; \"quem tem acesso a X?\" vira varredura");
        Rng r = new Rng(943);
        List<Models.User> us = Models.abacUsers(r);
        List<Models.Doc> ds = Models.abacDocs(r);
        System.out.printf("  %d pessoas (departamento, nível 0–2, 10%% terceirizadas), %,d documentos (pública/interna/confidencial), contexto (rede, hora)%n",
                us.size(), ds.size());
        System.out.println("  políticas (forbid vence permit; sem permit, nega):");
        for (Models.Policy p : Models.POLICIES) System.out.println("    " + p.id() + "  " + p.text());
        List<String> by = new ArrayList<>();
        int allowed = 0;
        final int N = 100_000;
        for (int i = 0; i < N; i++) {
            Models.User u = us.get(r.nextInt(us.size()));
            Models.Doc d = r.chance(0.3) ? ds.stream().filter(x -> x.owner() == u.id()).findFirst().orElse(ds.get(r.nextInt(ds.size()))) : ds.get(r.nextInt(ds.size()));
            String act = Models.ACTS[r.chance(0.8) ? 0 : 1 + r.nextInt(2)];
            Models.Ctx c = new Models.Ctx(r.chance(0.8), r.nextInt(24));
            Models.Decision dec = Models.decide(Models.POLICIES, u, d, act, c);
            if (dec.allowed()) allowed++;
            by.add(dec.by());
        }
        System.out.printf("%n  %,d requisições sorteadas: %.1f%% permitidas; quem decidiu:%n", N, pct(allowed, N));
        Models.tally(by).entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                .forEach(en -> System.out.printf("    %-16s %,7d  (%.1f%%)%n", en.getKey(), en.getValue(), pct(en.getValue(), N)));

        // a decisão depende do contexto: mesma pessoa e mesmo doc, respostas diferentes
        Models.Ctx corp = new Models.Ctx(true, 10), ext = new Models.Ctx(false, 10);
        long pairsAllowed = 0, ctxDependent = 0;
        for (Models.User u : us) for (Models.Doc d : ds) {
            boolean a = Models.decide(Models.POLICIES, u, d, "ler", corp).allowed();
            boolean b = Models.decide(Models.POLICIES, u, d, "ler", ext).allowed();
            if (a) pairsAllowed++;
            if (a != b) ctxDependent++;
        }
        System.out.printf("%n  ler, às 10h: %,d de %,d pares pessoa × doc liberados na rede corporativa; %,d (%.1f%% dos liberados) mudam só por estar fora dela%n",
                pairsAllowed, (long) us.size() * ds.size(), ctxDependent, pct(ctxDependent, pairsAllowed));

        // "quem pode ler o doc 7?" — sem índice reverso, avalia todo mundo em todo contexto
        Models.Doc target = ds.get(7);
        int corpOk = 0, extOk = 0;
        long evals = 0;
        for (Models.User u : us) {
            for (int h = 0; h < 24; h++) for (boolean net : new boolean[]{true, false}) evals += Models.decide(Models.POLICIES, u, target, "ler", new Models.Ctx(net, h)).evaluated();
            if (Models.decide(Models.POLICIES, u, target, "ler", corp).allowed()) corpOk++;
            if (Models.decide(Models.POLICIES, u, target, "ler", ext).allowed()) extOk++;
        }
        System.out.printf("  \"quem pode ler o doc 7 (%s, departamento %d)?\": %d pessoas na rede corporativa, %d fora dela; custou %,d avaliações de política%n",
                Models.CLASSES[target.cls()], target.dept(), corpOk, extOk, evals);

        // um atributo muda e o acesso muda junto, sem nenhuma linha de "concessão" para auditar
        Models.User u17 = us.stream().filter(x -> x.clearance() == 1 && !x.contractor()).findFirst().orElseThrow();
        Models.User moved = new Models.User(u17.id(), (u17.dept() + 1) % 6, u17.clearance(), u17.contractor());
        Models.User promoted = new Models.User(u17.id(), u17.dept(), 2, u17.contractor());
        int lost = 0, gained = 0, gainedP = 0;
        for (Models.Doc d : ds) {
            boolean before = Models.decide(Models.POLICIES, u17, d, "ler", corp).allowed();
            boolean afterMove = Models.decide(Models.POLICIES, moved, d, "ler", corp).allowed();
            if (before && !afterMove) lost++;
            if (!before && afterMove) gained++;
            if (!before && Models.decide(Models.POLICIES, promoted, d, "ler", corp).allowed()) gainedP++;
        }
        System.out.printf("  a pessoa %d (departamento %d, nível %d) muda de departamento no RH: perde %d e ganha %d documentos; subir para nível 2 dá mais %d%n",
                u17.id(), u17.dept(), u17.clearance(), lost, gained, gainedP);

        // uma política nova: só dá para saber o efeito reavaliando tudo
        List<Models.Policy> withP4 = new ArrayList<>(Models.POLICIES);
        withP4.add(new Models.Policy("P4", false, "permit ler se interna e departamento \"vizinho\" (mesma diretoria)"));
        long changed = 0;
        for (Models.User u : us) for (Models.Doc d : ds) {
            if (Models.decide(Models.POLICIES, u, d, "ler", corp).allowed() != Models.decide(withP4, u, d, "ler", corp).allowed()) changed++;
        }
        System.out.printf("  incluir P4 (\"interna e mesma diretoria\") muda %,d decisões; para saber, a demo reavaliou os %,d pares%n", changed, (long) us.size() * ds.size());
        System.out.println("  » O ABAC expressa contexto (rede, hora) que tuplas não expressam, mas responder \"quem acessa X?\" exige varrer");
        System.out.println("    pessoas × contextos, e uma mudança de atributo ou de política altera acessos sem deixar uma concessão para revisar.");
    }

    // ------------------------------------------------------------------ 4
    static void scenario4_checkAtScale() {
        title("Cenário 4 — Check numa empresa inteira: custo do sim e do não, profundidade e grupos em ciclo");
        Org org = new Org(94);
        long snap = org.store.now();
        System.out.printf("  %,d tuplas: %d pessoas, %d squads → %d times → 6 departamentos → todos; %d pastas; %,d documentos%n",
                org.store.size(snap), org.users.size(), org.squads.size(), org.teams.size(), org.folders.size(), org.docs.size());
        Rebac.Engine e = new Rebac.Engine(org.store);
        Rng r = new Rng(9404);
        final int N = 10_000;
        List<Long> yes = new ArrayList<>(), no = new ArrayList<>();
        int maxDepth = 0;
        int[] depthHist = new int[40];
        List<String[]> sample = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            String u = org.users.get(r.nextInt(org.users.size())), d = org.docs.get(r.nextInt(org.docs.size()));
            sample.add(new String[]{d, u});
            Rebac.Result res = e.check(d, "viewer", u, snap);
            (res.allowed() ? yes : no).add(res.reads());
            maxDepth = Math.max(maxDepth, res.maxDepth());
            if (res.allowed()) depthHist[res.maxDepth()]++;
        }
        System.out.printf("%n  %,d checks doc#viewer sorteados (pessoa e documento ao acaso):%n", N);
        System.out.printf("  %-10s %8s %14s %8s %8s %8s%n", "resposta", "checks", "leituras/média", "p50", "p99", "máx");
        for (int k = 0; k < 2; k++) {
            List<Long> l = k == 0 ? yes : no;
            long[] v = l.stream().mapToLong(Long::longValue).toArray();
            System.out.printf("  %-10s %,8d %14.1f %8d %8d %8d%n", k == 0 ? "sim" : "não", v.length, Arrays.stream(v).average().orElse(0),
                    percentile(v, 0.50), percentile(v, 0.99), percentile(v, 1.0));
        }
        System.out.printf("  profundidade máxima de um Check: %d%n", maxDepth);

        // limite de profundidade: barato contra ciclos, mas corta caminhos legítimos se for curto demais
        System.out.printf("%n  %-26s %14s %18s%n", "limite de profundidade", "\"sim\" perdidos", "checks no limite");
        for (int lim : new int[]{25, 12, 10, 8}) {
            Rebac.Engine el = new Rebac.Engine(org.store);
            el.depthLimit = lim;
            int lostYes = 0, hit = 0;
            for (String[] q : sample) if (el.check(q[0], "viewer", q[1], snap).depthExceeded()) hit++;
            for (String[] q : sample) {
                boolean full = e.check(q[0], "viewer", q[1], snap).allowed();
                if (full && !el.check(q[0], "viewer", q[1], snap).allowed()) lostYes++;
            }
            System.out.printf("  %-26d %,14d %,18d%n", lim, lostYes, hit);
        }

        // índice Leopard para grupos aninhados
        java.util.Map<String, Set<String>> idx = Rebac.leopard(org.store, org.users, snap);
        long entries = idx.values().stream().mapToLong(Set::size).sum();
        Rebac.Engine eL = new Rebac.Engine(org.store);
        eL.leopard = idx;
        long ry = 0, rn = 0, ny = 0;
        for (String[] q : sample) {
            Rebac.Result a = eL.check(q[0], "viewer", q[1], snap);
            if (a.allowed() != e.check(q[0], "viewer", q[1], snap).allowed()) throw new IllegalStateException("Leopard divergiu");
            if (a.allowed()) { ry += a.reads(); ny++; } else rn += a.reads();
        }
        System.out.printf("%n  índice Leopard (pessoa → grupos, fecho transitivo): %,d entradas para %d pessoas%n", entries, idx.size());
        System.out.printf("  leituras por Check com o índice: sim %.1f, não %.1f (sem índice: %.1f e %.1f)%n", (double) ry / ny, (double) rn / (N - ny),
                yes.stream().mapToLong(Long::longValue).average().orElse(0), no.stream().mapToLong(Long::longValue).average().orElse(0));
        org.store.write("group:dept1#member@group:team00#member");
        java.util.Map<String, Set<String>> idx2 = Rebac.leopard(org.store, org.users, org.store.now());
        long diff = 0;
        for (String u : org.users) diff += idx2.get(u).size() - idx.get(u).size();
        org.store.delete(Rebac.Tuple.parse("group:dept1#member@group:team00#member"));
        System.out.printf("  uma tupla de grupo (team00 também em dept1) muda %d entradas do índice: o preço é manter o fecho a cada escrita%n", diff);

        // um grupo em ciclo: alguém põe "todos" dentro de um squad
        org.store.write("group:squad000#member@group:todos#member");
        long snap2 = org.store.now();
        String pub = org.docs.stream().filter(d -> org.store.read(d, "parent", snap2).get(0).startsWith("folder:publico")).findFirst().orElseThrow();
        System.out.printf("%n  ciclo criado: group:squad000#member@group:todos#member (todos → dept0 → team00 → squad000 → todos)%n");
        System.out.printf("  %-44s %10s %10s %10s %12s%n", "user:externo pergunta " + pub + "#viewer", "resposta", "leituras", "checks", "bateu limite");
        for (int k = 0; k < 2; k++) {
            Rebac.Engine ec = new Rebac.Engine(org.store);
            ec.memoPerRequest = k == 1;
            Rebac.Result res = ec.check(pub, "viewer", "user:externo", snap2);
            System.out.printf("  %-44s %10s %,10d %,10d %12s%n", k == 0 ? "sem memo (só o limite de 25 segura)" : "memo por requisição (subpergunta 1×)",
                    res.allowed() ? "sim" : "não", res.reads(), res.dispatches(), res.depthExceeded() ? "sim" : "não");
        }
        System.out.println("  » Em média o \"não\" custa mais que o \"sim\": para negar, o motor esgota todos os caminhos. O limite de profundidade");
        System.out.println("    corta ciclos, e o memo por requisição evita refazer a mesma subpergunta dentro de um Check.");
    }

    // ------------------------------------------------------------------ 5
    static void scenario5_listing() {
        title("Cenário 5 — \"Quais documentos eu posso ver?\": pós-filtro × índice reverso × checar todos");
        Org org = new Org(94);
        long snap = org.store.now();
        Rebac.Engine e = new Rebac.Engine(org.store);
        System.out.println("  a tela pede os 20 documentos mais recentes que a pessoa pode ver");
        System.out.printf("%n  %-15s %15s %13s %13s %10s %12s %18s%n", "pessoa", "vê", "pós-filtro:", "", "", "índice", "checar os");
        System.out.printf("  %-15s %15s %13s %13s %10s %12s %18s%n", "", "", "checks", "leituras", "achados", "reverso", "6.000 (leituras)");
        for (String u : List.of("user:diretora", "user:u017", "user:externo")) {
            long r0 = org.store.reads;
            int all = 0;
            for (String d : org.docs) if (e.check(d, "viewer", u, snap).allowed()) all++;
            long allReads = org.store.reads - r0;
            Lookup.PostFilter pf = Lookup.postFilter(e, org.docs, u, 20, snap);
            Lookup.Reverse rv = Lookup.reverse(e, u, snap);
            if (rv.docs().size() != all) throw new IllegalStateException("índice reverso divergiu");
            System.out.printf("  %-15s %,7d (%4.1f%%) %,13d %,13d %10d %,12d %,18d%n", u, all, pct(all, org.docs.size()), pf.checks(), pf.reads(),
                    pf.page().size(), rv.reads(), allReads);
        }
        System.out.println("  (índice reverso: sobe dos sujeitos do usuário aos grupos, acha as concessões, desce as pastas e tira os bloqueados)");
        System.out.println("  » O pós-filtro é ótimo para quem vê quase tudo e péssimo para quem vê pouco: para o externo, varre os 6.000");
        System.out.println("    documentos e ainda não enche a página. O índice reverso parte do usuário e custa proporcional ao que ele alcança,");
        System.out.println("    mas é mais uma estrutura para manter consistente com as tuplas (o que o Leopard e os índices de lookup fazem).");
    }

    // ------------------------------------------------------------------ 6
    static void scenario6_newEnemy() {
        title("Cenário 6 — O \"new enemy\": remover o acesso e depois pôr conteúdo novo; zookies resolvem");
        // primeiro, o caso concreto com o store versionado
        Rebac.Store st = new Rebac.Store();
        for (String t : SMALL) st.write(t);
        long before = st.now();
        long removal = st.delete(Rebac.Tuple.parse("group:eng#member@group:infra#member"));
        long content = st.write("doc:roadmap#viewer@user:eva"); // a escrita do conteúdo pega um zookie (aqui, o próximo commit)
        Rebac.Engine e = new Rebac.Engine(st);
        System.out.printf("  t=%d: bruno vê doc:roadmap? %s%n", before, e.check("doc:roadmap", "viewer", "user:bruno", before).allowed() ? "sim" : "não");
        System.out.printf("  t=%d: remove group:eng#member@group:infra#member (bruno sai do eng)%n", removal);
        System.out.printf("  t=%d: alguém escreve o plano novo no roadmap; o app guarda o zookie %d junto do conteúdo%n", content, content);
        System.out.printf("  bruno abre o roadmap e o Check roda numa réplica atrasada (snapshot %d): %s%n", before,
                e.check("doc:roadmap", "viewer", "user:bruno", before).allowed() ? "sim → vê o conteúdo escrito depois de perder o acesso" : "não");
        System.out.printf("  com o zookie, o snapshot precisa ser ≥ %d: %s%n", content,
                e.check("doc:roadmap", "viewer", "user:bruno", content).allowed() ? "sim" : "não → negado, como deveria");

        final int N = 10_000;
        System.out.printf("%n  %,d tentativas: remoção em t = 0, conteúdo novo em [0, 1 s), leitura até 2 s depois; atraso da réplica exponencial,%n", N);
        System.out.printf("  média %.0f ms; réplica %.0f ms, líder %.0f ms (premissas)%n", Ops.LAG_MEAN_MS, Ops.REPLICA_MS, Ops.LEADER_MS);
        System.out.printf("  %-54s %12s %14s %14s%n", "como escolher o snapshot", "violações", "latência média", "foi ao líder");
        for (Ops.EnemyRow r : Ops.newEnemy(N, 946)) {
            System.out.printf("  %-54s %,6d (%4.1f%%) %11.2f ms %13.1f%%%n", r.policy(), r.violations(), pct(r.violations(), N), r.meanMs(), r.forwardedPct());
        }
        System.out.println("  » O zookie amarra a leitura a \"pelo menos tão novo quanto o conteúdo\": sem violação e quase sempre na réplica.");
        System.out.println("    Ir sempre ao líder também é correto, mas paga a latência em toda requisição; cache por TTL é o pior caso.");
    }

    // ------------------------------------------------------------------ 7
    static void scenario7_hotSpots() {
        title("Cenário 7 — Pontos quentes: cache por snapshot, cache de subproblemas e deduplicação");
        Org org = new Org(94);
        long snap = org.store.now();
        final int N = 100_000;
        final double RATE = 10_000; // checks por segundo
        Rng r = new Rng(947);
        double[] cum = new double[org.docs.size()];
        double acc = 0;
        for (int k = 0; k < cum.length; k++) cum[k] = acc += 1.0 / (k + 1);
        int[] perm = new int[org.docs.size()];
        for (int k = 0; k < perm.length; k++) perm[k] = k;
        for (int k = perm.length - 1; k > 0; k--) { int j = r.nextInt(k + 1); int t = perm[k]; perm[k] = perm[j]; perm[j] = t; }
        List<String[]> load = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int k = Arrays.binarySearch(cum, r.next() * acc);
            if (k < 0) k = -k - 1;
            load.add(new String[]{org.docs.get(perm[k]), org.users.get(r.nextInt(600))});
        }
        System.out.printf("  %,d checks em %.0f s (%,.0f por segundo); documentos com popularidade Zipf, pessoas ao acaso%n", N, N / RATE, RATE);
        System.out.printf("  %-46s %14s %18s %36s%n", "estratégia", "leituras/check", "acertos no cache", "chave mais lida (leituras)");
        String[] names = {"sem cache", "cache do resultado, snapshot de 1 s", "subproblemas, snapshot de 1 ms (dedup em voo)",
                "subproblemas, snapshot de 1 s", "subproblemas, snapshot de 10 s"};
        double[] quantum = {0, 1000, 1, 1000, 10_000};
        boolean[] sub = {false, false, true, true, true};
        for (int s = 0; s < names.length; s++) {
            Rebac.Engine e = new Rebac.Engine(org.store);
            org.store.readsByKey = new java.util.LinkedHashMap<>();
            long r0 = org.store.reads;
            e.cacheSubproblems = sub[s];
            long bucket = -1;
            for (int i = 0; i < N; i++) {
                double t = i * 1000.0 / RATE;
                if (quantum[s] > 0) {
                    long b = (long) Math.floor(t / quantum[s]);
                    if (b != bucket) { bucket = b; e.shared = new java.util.HashMap<>(); }
                }
                e.check(load.get(i)[0], "viewer", load.get(i)[1], snap);
            }
            var hot = org.store.readsByKey.entrySet().stream().max((a, b) -> a.getValue() - b.getValue() != 0 ? a.getValue() - b.getValue() : b.getKey().compareTo(a.getKey())).orElseThrow();
            long reads = org.store.reads - r0;
            System.out.printf("  %-46s %14.1f %18s %26s (%,d)%n", names[s], (double) reads / N, quantum[s] == 0 ? "—" : String.format("%,d", e.cacheHits),
                    hot.getKey(), hot.getValue());
        }
        org.store.readsByKey = null;
        System.out.println("  » Cachear só a pergunta inteira quase não ajuda: a combinação pessoa × documento raramente se repete.");
        System.out.println("    Os subproblemas (\"u017 é membro de dept2?\", \"u017 vê a pasta team21?\") se repetem muito, e o snapshot");
        System.out.println("    arredondado deixa requisições diferentes compartilharem o cache. O preço é a idade da resposta: até 1 s ou 10 s.");
    }

    // ------------------------------------------------------------------ 8
    static void scenario8_placement() {
        title("Cenário 8 — Onde avaliar: uma chamada por item × BatchCheck × avaliador local, e a queda do serviço");
        final int PAGES = 10_000;
        System.out.printf("  uma tela com 20 documentos, %,d telas; RTT até o serviço de authz log-normal (mediana 1 ms, σ = 0,4, 1%% × 10), 0,3 ms de avaliação%n", PAGES);
        System.out.printf("  %-52s %10s %10s%n", "como a tela pergunta", "p50", "p99");
        for (Ops.Placement p : Ops.placement(PAGES, 20, 948)) System.out.printf("  %-52s %7.2f ms %7.2f ms%n", p.how(), p.p50(), p.p99());
        System.out.println("  (o avaliador local responde em 0,02 ms por item, mas com tuplas replicadas que podem estar segundos atrasadas)");

        List<Ops.Outage> outs = Ops.outage(949);
        System.out.printf("%n  o serviço de authz fica 60 s fora do ar, a 2.000 req/s: %,d requisições, das quais %,d seriam \"não\"%n",
                outs.get(0).errors(), outs.get(1).wronglyAllowed());
        System.out.println("  (chaves pessoa × documento com popularidade Zipf entre 50.000, 5% delas \"não\"; cache local aquecido no minuto anterior)");
        System.out.printf("  %-34s %20s %20s %22s%n", "comportamento", "requisições negadas", "\"sim\" negados", "\"não\" liberados");
        for (Ops.Outage o : outs) {
            System.out.printf("  %-34s %,20d %,20d %,22d%n", o.how(), o.errors(), o.wronglyDenied(), o.wronglyAllowed());
        }
        System.out.println("  » Fail open transforma uma queda em vazamento; fail closed, numa indisponibilidade do produto inteiro.");
        System.out.println("    O cache local de decisões não muda a regra (continua fechado), mas reduz quem fica sem resposta.");
    }

    static double pct(long a, long b) {
        return b == 0 ? 0 : 100.0 * a / b;
    }

    static long percentile(long[] v, double p) {
        long[] c = Arrays.copyOf(v, v.length);
        Arrays.sort(c);
        return c[Math.min(c.length - 1, (int) Math.ceil(p * c.length) - 1)];
    }
}
