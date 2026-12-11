package systemdesign.partitioning.coordination;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Receitas construídas por cima das primitivas (nós efêmeros sequenciais + watches).
 *
 * Eleição de líder e lock são a mesma receita: cada candidato cria um nó efêmero sequencial em
 * {@code dir}; o de menor número é o líder (ou o dono do lock). Se ele morrer, a sessão expira, o nó
 * some e o próximo assume. A diferença está em QUEM observa O QUÊ:
 *  - HERD (efeito manada): todos observam a lista de filhos; qualquer mudança acorda todos;
 *  - CHAIN: cada um observa só o nó imediatamente anterior; a morte do líder acorda só o seguinte.
 */
final class Recipes {

    private Recipes() {
    }

    enum Style { HERD, CHAIN }

    /** Mantém a sessão viva com pings a cada timeout/3, enquanto {@code alive} for verdadeiro. */
    static void keepAlive(Clock clock, CoordinationService.Session s, BooleanSupplier alive) {
        long every = Math.max(1, s.timeoutMs / 3);
        clock.after(every, () -> {
            if (s.expired) return;
            if (alive.getAsBoolean()) s.ping();
            keepAlive(clock, s, alive);
        });
    }

    static final class Candidate {
        final String name;
        final String dir;
        final Style style;
        final CoordinationService zk;
        final CoordinationService.Session session;
        String myNode;
        boolean leader;
        long token;
        int checks;
        Runnable onLeader = () -> { };

        Candidate(String name, String dir, Style style, CoordinationService zk, long sessionTimeoutMs) {
            this.name = name;
            this.dir = dir;
            this.style = style;
            this.zk = zk;
            this.session = zk.connect(name, sessionTimeoutMs);
        }

        void join() {
            myNode = zk.create(session, dir + "/n_", name, true, true);
            check();
        }

        /** Sou o menor? Se não, observo (CHAIN: o anterior; HERD: a lista inteira). */
        void check() {
            if (session.expired || leader) return;
            checks++;
            List<String> kids = zk.children(dir, style == Style.HERD ? e -> check() : null);
            String mine = myNode.substring(dir.length() + 1);
            int idx = kids.indexOf(mine);
            if (idx < 0) return;
            if (idx == 0) {
                leader = true;
                token = zk.peek(myNode).czxid;            // fencing token: só cresce
                onLeader.run();
                return;
            }
            if (style == Style.CHAIN) {
                String prev = dir + "/" + kids.get(idx - 1);
                if (!zk.exists(prev, e -> check())) check();   // o anterior sumiu entre as duas leituras
            }
        }
    }

    /** O recurso protegido pelo lock: aceita ou recusa escritas pelo fencing token (exemplo 12). */
    static final class Storage {
        final boolean fencing;
        long highestToken;
        String value = "";
        final List<String> history = new ArrayList<>();
        int rejected;

        Storage(boolean fencing) {
            this.fencing = fencing;
        }

        boolean write(String who, long token, String v, long now) {
            if (fencing && token < highestToken) {
                rejected++;
                history.add(String.format("t=%5d ms  %s (token %d) → RECUSADA: já vi o token %d", now, who, token, highestToken));
                return false;
            }
            highestToken = Math.max(highestToken, token);
            value = v;
            history.add(String.format("t=%5d ms  %s (token %d) → gravou \"%s\"", now, who, token, v));
            return true;
        }
    }
}
