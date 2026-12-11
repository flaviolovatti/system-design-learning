package systemdesign.partitioning.consistenthashing;

import java.util.ArrayList;
import java.util.List;

/**
 * A abordagem ingênua: nó = nós[hash(chave) % N].
 *
 * Distribui bem e é O(1), mas o resultado depende de N. Quando N muda (um nó entra
 * ou cai), quase todas as chaves mudam de nó: de 4 para 5 nós, uma chave só fica
 * onde estava se hash % 4 == hash % 5, o que acontece para 1 em cada 5 chaves.
 * 80% das chaves se movem. Num cache, isso é 80% de cache miss de uma vez.
 */
public final class ModuloLocator implements NodeLocator {

    private final HashFunction hash;
    private final List<String> nodes = new ArrayList<>();

    public ModuloLocator(HashFunction hash) {
        this.hash = hash;
    }

    @Override
    public synchronized String nodeFor(String key) {
        if (nodes.isEmpty()) throw new IllegalStateException("nenhum nó");
        return nodes.get((int) (hash.hash(key) % nodes.size()));
    }

    @Override
    public synchronized void addNode(String node) {
        nodes.add(node);
    }

    @Override
    public synchronized void removeNode(String node) {
        nodes.remove(node);
    }

    @Override
    public String name() {
        return "hash % N";
    }
}
