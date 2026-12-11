package systemdesign.partitioning.consistenthashing;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Anel de consistent hashing com nós virtuais (vnodes).
 *
 * Ideia central: chaves e nós são mapeados para o MESMO espaço circular [0, 2^32).
 * O dono de uma chave é o primeiro nó encontrado andando no sentido horário a partir
 * do hash da chave:
 *
 *           0
 *        .--A--.          chave k (hash 0x9A...) → anda no sentido horário
 *      D         B        → primeiro nó encontrado: C
 *      |    k    |
 *        '--C--'
 *
 * Quando um nó entra, ele só "rouba" as chaves do arco entre ele e o nó anterior.
 * Quando um nó sai, só as chaves dele passam para o próximo. Em média, só K/N chaves
 * se movem (K chaves, N nós), em vez de quase todas como no hash % N.
 *
 * NÓS VIRTUAIS: cada nó físico aparece V vezes no anel ("A#0", "A#1", ...). Sem isso,
 * com poucos nós, os arcos ficam muito desiguais (um nó pode pegar 50% das chaves) e,
 * quando um nó cai, toda a carga dele vai para UM único vizinho. Com V pontos por nó,
 * os arcos se misturam: a carga fica equilibrada e se redistribui entre todos.
 *
 * PESO: um nó com o dobro de capacidade recebe o dobro de vnodes.
 *
 * CONCORRÊNCIA: lookups são muito mais frequentes que mudanças de topologia. O anel é
 * um mapa imutável publicado numa variável volatile (copy-on-write): leitores nunca
 * bloqueiam e sempre veem um anel completo; escritores criam uma cópia e trocam a
 * referência.
 */
public final class ConsistentHashRing implements NodeLocator {

    private final HashFunction hash;
    private final int vnodesPerWeight;

    // Snapshot imutável do anel: posição → nó físico. Trocado inteiro a cada mudança.
    private volatile NavigableMap<Long, String> ring = Collections.emptyNavigableMap();
    private final Map<String, Integer> weights = new LinkedHashMap<>();   // protegido por "this"

    public ConsistentHashRing(HashFunction hash, int vnodesPerWeight) {
        if (vnodesPerWeight <= 0) throw new IllegalArgumentException("vnodes deve ser > 0");
        this.hash = hash;
        this.vnodesPerWeight = vnodesPerWeight;
    }

    // ---------------------------------------------------------------- leitura (sem lock)

    /** Dono da chave: primeiro vnode no sentido horário a partir de hash(chave). */
    @Override
    public String nodeFor(String key) {
        NavigableMap<Long, String> snapshot = ring;            // uma leitura volatile, depois só o snapshot
        if (snapshot.isEmpty()) throw new IllegalStateException("anel vazio");

        long h = hash.hash(key);                               // passo 1: posição da chave no anel
        Map.Entry<Long, String> owner = snapshot.ceilingEntry(h);   // passo 2: próximo vnode ≥ h, O(log n)
        if (owner == null) owner = snapshot.firstEntry();      // passo 3: passou do fim → dá a volta
        return owner.getValue();
    }

    /**
     * Lista de preferência para replicação (como no Dynamo/Cassandra): os primeiros
     * {@code replicas} nós FÍSICOS DISTINTOS no sentido horário. Vnodes de um nó já
     * escolhido são pulados, senão as 3 réplicas poderiam cair na mesma máquina.
     */
    public List<String> nodesFor(String key, int replicas) {
        NavigableMap<Long, String> snapshot = ring;
        if (snapshot.isEmpty()) throw new IllegalStateException("anel vazio");

        long h = hash.hash(key);
        Set<String> chosen = new LinkedHashSet<>();
        collect(snapshot.tailMap(h, true).values(), chosen, replicas);   // de h até o fim
        collect(snapshot.headMap(h, false).values(), chosen, replicas);  // dá a volta
        return new ArrayList<>(chosen);
    }

    private static void collect(Collection<String> owners, Set<String> chosen, int replicas) {
        for (String node : owners) {
            if (chosen.size() == replicas) return;
            chosen.add(node);                                  // Set ignora repetidos (vnodes do mesmo nó)
        }
    }

    // ---------------------------------------------------------------- escrita (copy-on-write)

    @Override
    public void addNode(String node) {
        addNode(node, 1);
    }

    public synchronized void addNode(String node, int weight) {
        if (weights.containsKey(node)) throw new IllegalArgumentException("nó já existe: " + node);
        TreeMap<Long, String> copy = new TreeMap<>(ring);
        for (int i = 0; i < vnodesPerWeight * weight; i++) {
            // Colisão de posição é raríssima em 2^32; se acontecer, o primeiro dono fica.
            copy.putIfAbsent(hash.hash(node + "#" + i), node);
        }
        weights.put(node, weight);
        ring = Collections.unmodifiableNavigableMap(copy);     // publica o novo anel de uma vez
    }

    @Override
    public synchronized void removeNode(String node) {
        if (weights.remove(node) == null) return;
        TreeMap<Long, String> copy = new TreeMap<>(ring);
        copy.values().removeIf(node::equals);
        ring = Collections.unmodifiableNavigableMap(copy);
    }

    // ---------------------------------------------------------------- observabilidade

    /** Fração do anel (0..1) que cada nó possui: a carga esperada dele. */
    public Map<String, Double> ownership() {
        NavigableMap<Long, String> snapshot = ring;
        Map<String, Double> share = new LinkedHashMap<>();
        Long previous = snapshot.isEmpty() ? null : snapshot.lastKey() - HashFunction.RING_SIZE;
        for (Map.Entry<Long, String> e : snapshot.entrySet()) {
            // o vnode é dono do arco (anterior, ele]
            share.merge(e.getValue(), (double) (e.getKey() - previous) / HashFunction.RING_SIZE, Double::sum);
            previous = e.getKey();
        }
        return share;
    }

    public int ringSize() {
        return ring.size();
    }

    @Override
    public String name() {
        return "anel (" + vnodesPerWeight + " vnodes)";
    }
}
