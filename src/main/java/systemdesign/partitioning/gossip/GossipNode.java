package systemdesign.partitioning.gossip;

import systemdesign.partitioning.gossip.FailureDetector.ArrivalWindow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Um nó do cluster. Não existe coordenador: cada nó tem a SUA visão da lista de membros.
 *
 * A cada segundo, o nó incrementa o próprio heartbeat (um contador) e troca a lista inteira com um
 * par aleatório (push-pull: manda a sua, recebe a dele). Ao juntar, fica com o maior heartbeat de
 * cada membro. Um heartbeat que só cresce é melhor que um horário: não depende de relógios sincronizados.
 *
 * Cada vez que o heartbeat de um par aumenta, o detector de falhas registra "chegou notícia dele agora".
 * Se a notícia para de chegar, a suspeita cresce, até o par ser marcado como DOWN nesta visão.
 */
final class GossipNode {

    /** O que este nó sabe sobre um membro. */
    static final class Member {
        long heartbeat;
        final ArrivalWindow window;
        boolean suspected;

        Member(long heartbeat, ArrivalWindow window) {
            this.heartbeat = heartbeat;
            this.window = window;
        }
    }

    final int id;
    boolean up = true;
    long pausedUntil = -1;
    long heartbeat;
    final Map<Integer, Member> members = new TreeMap<>();

    GossipNode(int id) {
        this.id = id;
    }

    boolean pausedAt(long now) {
        return now < pausedUntil;
    }

    /** O digest que vai na mensagem: id → heartbeat de todos que este nó conhece, inclusive ele mesmo. */
    Map<Integer, Long> digest() {
        Map<Integer, Long> d = new TreeMap<>();
        d.put(id, heartbeat);
        members.forEach((k, m) -> d.put(k, m.heartbeat));
        return d;
    }

    /** Junta um digest recebido. Devolve os membros que este nó não conhecia (para a demo). */
    List<Integer> merge(Map<Integer, Long> digest, long now, long initialIntervalMs) {
        List<Integer> learned = new ArrayList<>();
        for (Map.Entry<Integer, Long> e : digest.entrySet()) {
            int peer = e.getKey();
            if (peer == id) continue;
            long hb = e.getValue();
            Member m = members.get(peer);
            if (m == null) {
                members.put(peer, new Member(hb, new ArrivalWindow(now, initialIntervalMs)));
                learned.add(peer);
            } else if (hb > m.heartbeat) {
                m.heartbeat = hb;
                m.window.arrived(now);   // notícia nova deste par: alimenta o detector
            }
        }
        return learned;
    }

    List<Integer> knownPeers() {
        return new ArrayList<>(members.keySet());
    }
}
