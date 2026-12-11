package systemdesign.casestudies.kvstore;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * O cluster: nós num anel, um coordenador por requisição e as regras do Dynamo.
 *
 *  - put: o coordenador manda a escrita para os N donos da chave e responde com W confirmações.
 *    Com SLOPPY QUORUM, se um dono está fora (ou do outro lado de uma partição), o próximo nó saudável
 *    do anel aceita a escrita com um HINT e a devolve quando o dono volta.
 *  - get: lê dos N primeiros nós saudáveis, responde com as R mais rápidas e junta as versões:
 *    o que for dominado some; o que for concorrente volta como IRMÃS para o cliente reconciliar.
 *    Com READ REPAIR, quem respondeu com versão velha recebe a nova.
 *
 * Latência: cada resposta leva 1 ms + exponencial de média 1 ms; 2% das respostas levam +20 a 60 ms
 * (pausa, disco). A resposta ao cliente sai quando chega a W-ésima (ou R-ésima) confirmação.
 */
final class Cluster {

    record Write(boolean ok, int acks, int hinted, double latencyMs) {
    }

    record Read(boolean ok, List<Versioned> siblings, double latencyMs, int repaired) {
    }

    final Ring ring;
    final Map<String, Node> nodes = new LinkedHashMap<>();
    final Random rng;
    int n = 3, r = 2, w = 2;
    boolean sloppy = true, readRepair = true;
    /** Partição: nós em lados diferentes não se falam. null = rede inteira. */
    Set<String> sideA;
    double tailProb = 0.02;
    String slowNode;      // um nó com o disco lento (cenário de latência)
    long now;             // relógio de parede simulado, para o LWW
    /** Último contador emitido por cada coordenador: cada escrita ganha um ponto único. */
    private final Map<String, Long> counterOf = new java.util.HashMap<>();

    Cluster(int nodes, int vnodes, long seed) {
        ring = new Ring(vnodes);
        rng = new Random(seed);
        for (int i = 1; i <= nodes; i++) addNode("n" + i);
    }

    Node addNode(String id) {
        Node node = new Node(id);
        nodes.put(id, node);
        ring.add(id);
        return node;
    }

    boolean reachable(String a, String b) {
        if (sideA == null) return true;
        return sideA.contains(a) == sideA.contains(b);
    }

    boolean usable(String coord, String node) {
        return nodes.get(node).up && reachable(coord, node);
    }

    double latency(String node) {
        double l = 1 + -Math.log(1 - rng.nextDouble());
        if (rng.nextDouble() < tailProb) l += 20 + 40 * rng.nextDouble();
        if (node.equals(slowNode)) l += 15 + 30 * rng.nextDouble();
        return l;
    }

    /** Escreve um valor novo a partir do contexto lido (ctx = merge dos clocks das irmãs lidas). */
    Write put(String coord, String key, String value, VClock ctx) {
        Versioned v = new Versioned(value, ctx, coord, counterOf.merge(coord, 1L, Long::sum), now);
        List<String> walk = ring.walk(key);
        List<String> owners = walk.subList(0, Math.min(n, walk.size()));
        List<Double> lats = new ArrayList<>();
        int hinted = 0;
        List<String> missing = new ArrayList<>();
        for (String o : owners) {
            if (usable(coord, o)) {
                nodes.get(o).apply(key, v);
                lats.add(latency(o));
            } else missing.add(o);
        }
        if (sloppy) {
            for (int i = owners.size(); i < walk.size() && !missing.isEmpty(); i++) {
                String sub = walk.get(i);
                if (!usable(coord, sub)) continue;
                Node s = nodes.get(sub);
                s.hint(missing.remove(0), key, v);
                lats.add(latency(sub));
                hinted++;
            }
        }
        lats.sort(null);
        boolean ok = lats.size() >= w;
        return new Write(ok, lats.size(), hinted, ok ? lats.get(w - 1) : Double.NaN);
    }

    Read get(String coord, String key) {
        List<String> walk = ring.walk(key);
        List<String> targets = new ArrayList<>();
        for (int i = 0; i < walk.size() && targets.size() < n; i++) {
            String t = walk.get(i);
            boolean owner = i < n;
            if (usable(coord, t) && (owner || sloppy)) targets.add(t);
        }
        record Resp(String node, double lat, List<Versioned> vs) {
        }
        List<Resp> resps = new ArrayList<>();
        for (String t : targets) {
            Node nd = nodes.get(t);
            List<Versioned> vs = new ArrayList<>(nd.read(key));
            for (List<Node.Hint> hs : nd.hints.values())          // réplicas guardadas para outros também respondem
                for (Node.Hint h : hs) if (h.key().equals(key)) vs.add(h.v());
            resps.add(new Resp(t, latency(t), vs));
        }
        resps.sort((a, b) -> Double.compare(a.lat, b.lat));
        if (resps.size() < r) return new Read(false, List.of(), Double.NaN, 0);
        List<Resp> used = resps.subList(0, r);
        List<Versioned> all = new ArrayList<>();
        for (Resp x : used) all.addAll(x.vs);
        List<Versioned> merged = reconcile(all);
        int repaired = 0;
        if (readRepair) {
            for (Resp x : resps) {                    // inclusive as respostas que chegaram depois da R-ésima
                for (Versioned v : merged) if (nodes.get(x.node).apply(key, v)) repaired++;
            }
        }
        return new Read(true, merged, used.get(r - 1).lat, repaired);
    }

    /** Fica só com as versões que nenhuma outra domina (as irmãs). */
    static List<Versioned> reconcile(Collection<Versioned> vs) {
        List<Versioned> out = new ArrayList<>();
        for (Versioned v : vs) {
            boolean dominated = false;
            for (Versioned o : vs) {
                if (o != v && !o.sameEvent(v) && o.descends(v)) { dominated = true; break; }
            }
            boolean dup = out.stream().anyMatch(o -> o.sameEvent(v));
            if (!dominated && !dup) out.add(v);
        }
        return out;
    }

    /** Hinted handoff: cada nó tenta devolver o que guardou para donos que voltaram e são alcançáveis. */
    int deliverHints() {
        int delivered = 0;
        for (Node holder : nodes.values()) {
            if (!holder.up) continue;
            for (var it = holder.hints.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                Node owner = nodes.get(e.getKey());
                if (owner == null || !owner.up || !reachable(holder.id, owner.id)) continue;
                for (Node.Hint h : e.getValue()) { owner.apply(h.key(), h.v()); delivered++; }
                it.remove();
            }
        }
        return delivered;
    }

    List<String> owners(String key) {
        return ring.preferenceList(key, n);
    }
}
