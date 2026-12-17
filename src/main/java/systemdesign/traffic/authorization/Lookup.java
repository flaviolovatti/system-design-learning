package systemdesign.traffic.authorization;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * "Quais documentos eu posso ver?" de três jeitos (cenário 5): pós-filtro (checar um por um na ordem da lista),
 * índice reverso (andar das tuplas do usuário até os documentos) e checar todos.
 */
final class Lookup {

    record PostFilter(List<String> page, int checks, long reads) {
    }

    /** Percorre os documentos do mais novo para o mais antigo e checa cada um até juntar k. */
    static PostFilter postFilter(Rebac.Engine e, List<String> docsOldestFirst, String user, int k, long snap) {
        long r0 = e.store.reads;
        List<String> page = new ArrayList<>();
        int checks = 0;
        for (int i = docsOldestFirst.size() - 1; i >= 0 && page.size() < k; i--) {
            checks++;
            if (e.check(docsOldestFirst.get(i), "viewer", user, snap).allowed()) page.add(docsOldestFirst.get(i));
        }
        return new PostFilter(page, checks, e.store.reads - r0);
    }

    record Reverse(Set<String> docs, int subjects, int folders, int candidates, long reads) {
    }

    /**
     * Índice reverso: (1) de quais grupos o usuário é membro, subindo pelos sujeitos; (2) quais pastas e documentos
     * esses sujeitos recebem; (3) descer as pastas até os documentos; (4) tirar os bloqueados.
     */
    static Reverse reverse(Rebac.Engine e, String user, long snap) {
        Rebac.Store st = e.store;
        long r0 = st.reads;
        Set<String> subjects = new LinkedHashSet<>(List.of(user));
        Deque<String> q = new ArrayDeque<>(List.of(user));
        Set<String> grantFolders = new LinkedHashSet<>(), candidates = new LinkedHashSet<>();
        while (!q.isEmpty()) {
            for (Rebac.Tuple t : st.readBySubject(q.poll(), snap)) {
                String type = Rebac.type(t.object());
                if (t.relation().equals("member")) {
                    String us = t.object() + "#member";
                    if (subjects.add(us)) q.add(us);
                } else if (t.relation().equals("viewer") || t.relation().equals("editor") || t.relation().equals("owner")) {
                    if (type.equals("folder")) grantFolders.add(t.object());
                    else candidates.add(t.object());
                }
            }
        }
        Set<String> seen = new LinkedHashSet<>(grantFolders);
        Deque<String> fq = new ArrayDeque<>(grantFolders);
        while (!fq.isEmpty()) {
            for (Rebac.Tuple t : st.readBySubject(fq.poll(), snap)) {
                if (!t.relation().equals("parent")) continue;
                if (Rebac.type(t.object()).equals("folder")) {
                    if (seen.add(t.object())) fq.add(t.object());
                } else candidates.add(t.object());
            }
        }
        Set<String> out = new LinkedHashSet<>();
        for (String d : candidates) if (!e.check(d, "blocked", user, snap).allowed()) out.add(d);
        return new Reverse(out, subjects.size(), seen.size(), candidates.size(), st.reads - r0);
    }
}
