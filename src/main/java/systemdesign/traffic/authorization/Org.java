package systemdesign.traffic.authorization;

import java.util.ArrayList;
import java.util.List;

/**
 * Empresa sintética para os cenários 4, 5 e 7, gerada com semente fixa.
 *
 * Grupos aninhados em 4 níveis (squad → time → departamento → todos), pastas em árvore por departamento e por time,
 * uma pasta pública para todo mundo e documentos espalhados nas pastas. Alguns documentos têm leitor direto,
 * dono e bloqueio de um squad. Duas pessoas especiais: a diretora (membro dos 6 departamentos) e um externo
 * (só alguns documentos compartilhados com ele).
 */
final class Org {
    static final int DEPTS = 6, TEAMS_PER_DEPT = 5, SQUADS_PER_TEAM = 2, USERS = 600, DOCS = 6000;

    final Rebac.Store store = new Rebac.Store();
    final List<String> users = new ArrayList<>();
    final List<String> docs = new ArrayList<>();
    final List<String> folders = new ArrayList<>();
    final List<String> squads = new ArrayList<>();
    final List<String> teams = new ArrayList<>();

    Org(int seed) {
        Rng r = new Rng(seed);
        for (int d = 0; d < DEPTS; d++) {
            store.write("group:todos#member@group:dept" + d + "#member");
            store.write("folder:d" + d + "#viewer@group:dept" + d + "#member");
            folders.add("folder:d" + d);
            for (int t = 0; t < TEAMS_PER_DEPT; t++) {
                String team = "team" + d + t;
                teams.add(team);
                store.write("group:dept" + d + "#member@group:" + team + "#member");
                for (int s = 0; s < SQUADS_PER_TEAM; s++) {
                    String sq = "squad" + d + t + s;
                    squads.add(sq);
                    store.write("group:" + team + "#member@group:" + sq + "#member");
                }
                String tf = "folder:" + team;
                store.write(tf + "#parent@folder:d" + d);
                store.write(tf + "#editor@group:" + team + "#member");
                folders.add(tf);
                List<String> mine = new ArrayList<>(List.of(tf));
                for (int k = 0; k < 4; k++) {
                    String sf = "folder:" + team + "s" + k;
                    store.write(sf + "#parent@" + mine.get(r.nextInt(mine.size())));
                    mine.add(sf);
                    folders.add(sf);
                }
            }
        }
        // compartilhamentos entre times: 10% das subpastas ganham leitor de outro time
        for (String f : folders) {
            if (f.matches("folder:team\\d\\ds\\d") && r.chance(0.10)) {
                store.write(f + "#viewer@group:" + teams.get(r.nextInt(teams.size())) + "#member");
            }
        }
        store.write("folder:publico#viewer@group:todos#member");
        folders.add("folder:publico");
        for (int k = 0; k < 3; k++) {
            store.write("folder:publico" + k + "#parent@folder:publico");
            folders.add("folder:publico" + k);
        }
        for (int u = 0; u < USERS; u++) {
            String user = String.format("user:u%03d", u);
            users.add(user);
            store.write("group:" + squads.get(r.nextInt(squads.size())) + "#member@" + user);
            if (r.chance(0.20)) store.write("group:" + squads.get(r.nextInt(squads.size())) + "#member@" + user);
        }
        for (int d = 0; d < DEPTS; d++) store.write("group:dept" + d + "#member@user:diretora");
        users.add("user:diretora");
        users.add("user:externo");
        List<String> teamFolders = folders.stream().filter(f -> f.startsWith("folder:team")).toList();
        for (int i = 0; i < DOCS; i++) {
            String doc = String.format("doc:%05d", i);
            docs.add(doc);
            String parent = r.chance(0.05) ? "folder:publico" + r.nextInt(3) : teamFolders.get(r.nextInt(teamFolders.size()));
            store.write(doc + "#parent@" + parent);
            store.write(doc + "#owner@" + users.get(r.nextInt(USERS)));
            if (r.chance(0.10)) store.write(doc + "#viewer@" + users.get(r.nextInt(USERS)));
            if (r.chance(0.03)) store.write(doc + "#blocked@group:" + squads.get(r.nextInt(squads.size())) + "#member");
        }
        for (int k = 0; k < 12; k++) store.write(docs.get(r.nextInt(DOCS)) + "#viewer@user:externo");
    }
}
