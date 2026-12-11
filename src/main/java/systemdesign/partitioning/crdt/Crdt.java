package systemdesign.partitioning.crdt;

/**
 * CRDT (Conflict-free Replicated Data Type), na variante state-based (CvRDT).
 *
 * Cada réplica aceita escritas sozinha, sem perguntar a ninguém. De vez em quando, réplicas trocam
 * o estado inteiro e fazem {@link #merge}. Para que todas cheguem ao MESMO valor, não importa a ordem
 * nem quantas vezes as mensagens cheguem, o merge precisa ser:
 *  - comutativo:   a.merge(b) == b.merge(a)
 *  - associativo:  (a.merge(b)).merge(c) == a.merge(b.merge(c))
 *  - idempotente:  a.merge(a) == a
 * (em termos matemáticos: o merge é o "supremo" de um semirreticulado, e o estado só "cresce").
 *
 * Com isso, a convergência vem de graça: basta que toda atualização acabe chegando a todos
 * (gossip do exemplo 19, anti-entropy do exemplo 24), em qualquer ordem, com duplicatas.
 */
interface Crdt<T extends Crdt<T>> {

    /** Devolve um NOVO estado: o merge deste com {@code other}. Nunca altera nenhum dos dois. */
    T merge(T other);

    /** Cópia independente (para simular o estado viajando pela rede). */
    T copy();

    /** Tamanho aproximado do estado serializado, em bytes (metadados incluídos). */
    int sizeBytes();
}
