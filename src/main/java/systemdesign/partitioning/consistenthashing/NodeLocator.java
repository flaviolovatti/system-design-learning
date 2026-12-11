package systemdesign.partitioning.consistenthashing;

/**
 * "Dada uma chave, qual nó é o dono dela?" — contrato comum ao hash por módulo
 * (a abordagem ingênua) e ao anel de consistent hashing.
 */
public interface NodeLocator {

    String nodeFor(String key);

    void addNode(String node);

    void removeNode(String node);

    String name();
}
