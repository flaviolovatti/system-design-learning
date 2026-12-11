package systemdesign.storage.btree;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * B+tree: o índice de quase todo banco relacional (InnoDB, Postgres, SQLite, SQL Server, Oracle).
 *
 *  - Os dados ficam em PÁGINAS de tamanho fixo (8 ou 16 KB). Uma página interna guarda centenas de
 *    chaves separadoras e ponteiros para filhos: com fanout ~400, três níveis indexam 64 milhões de
 *    linhas e quatro, 25 bilhões. Uma busca lê uma página por nível.
 *  - Só as FOLHAS guardam os valores, e cada folha aponta para a próxima: um scan de intervalo desce
 *    uma vez e depois segue a lista encadeada, em ordem.
 *  - Atualizar é NO LUGAR: acha a folha e muda a página. Quando ela enche, SPLIT: metade das chaves
 *    vai para uma página nova, e o pai ganha uma separadora (o que pode dividir o pai, até a raiz:
 *    é só assim que a árvore cresce em altura, e por isso ela é sempre balanceada).
 *
 * Cada página tem um id; toda leitura e modificação passa pelo {@link BufferPool}, que conta o I/O.
 */
final class BPlusTree {

    abstract static class Page {
        final int id;
        final List<String> keys = new ArrayList<>();

        Page(int id) {
            this.id = id;
        }

        abstract boolean leaf();
    }

    static final class Leaf extends Page {
        final List<String> values = new ArrayList<>();
        Leaf next;

        Leaf(int id) {
            super(id);
        }

        boolean leaf() {
            return true;
        }
    }

    static final class Internal extends Page {
        final List<Page> children = new ArrayList<>();   // children.size() == keys.size() + 1

        Internal(int id) {
            super(id);
        }

        boolean leaf() {
            return false;
        }
    }

    private record Split(String separator, Page right) {
    }

    final int leafCapacity;
    final int internalCapacity;
    /** Split "pela direita": inserir depois da última chave da última folha abre uma folha nova em vez de dividir ao meio. */
    final boolean rightmostSplit;
    final BufferPool pool;
    private Page root;
    private int nextId;
    long splits, leafSplits;

    BPlusTree(int leafCapacity, int internalCapacity, boolean rightmostSplit, BufferPool pool) {
        this.leafCapacity = leafCapacity;
        this.internalCapacity = internalCapacity;
        this.rightmostSplit = rightmostSplit;
        this.pool = pool;
        this.root = new Leaf(nextId++);
        pool.created(root.id);
    }

    /** Capacidades a partir do tamanho da página e das entradas (como um banco calcula quantas cabem). */
    static BPlusTree forPage(int pageBytes, int leafEntryBytes, int internalEntryBytes, boolean rightmostSplit, BufferPool pool) {
        int header = 96;
        return new BPlusTree((pageBytes - header) / leafEntryBytes, (pageBytes - header) / internalEntryBytes, rightmostSplit, pool);
    }

    // ---------- busca ----------

    String get(String key) {
        Leaf leaf = findLeaf(key);
        int i = Collections.binarySearch(leaf.keys, key);
        return i >= 0 ? leaf.values.get(i) : null;
    }

    /** Caminho da raiz até a folha, lendo uma página por nível. */
    private Leaf findLeaf(String key) {
        Page p = root;
        pool.read(p.id);
        while (!p.leaf()) {
            Internal in = (Internal) p;
            p = in.children.get(childIndex(in, key));
            pool.read(p.id);
        }
        return (Leaf) p;
    }

    private static int childIndex(Internal in, String key) {
        int i = Collections.binarySearch(in.keys, key);
        return i >= 0 ? i + 1 : -i - 1;
    }

    /** Lê {@code limit} entradas a partir de {@code from}: desce uma vez, depois segue a lista de folhas. */
    List<Map.Entry<String, String>> scan(String from, int limit) {
        List<Map.Entry<String, String>> out = new ArrayList<>();
        Leaf leaf = findLeaf(from);
        int i = Collections.binarySearch(leaf.keys, from);
        i = i >= 0 ? i : -i - 1;
        while (leaf != null && out.size() < limit) {
            for (; i < leaf.keys.size() && out.size() < limit; i++) out.add(Map.entry(leaf.keys.get(i), leaf.values.get(i)));
            leaf = leaf.next;
            i = 0;
            if (leaf != null && out.size() < limit) pool.read(leaf.id);
        }
        return out;
    }

    // ---------- escrita ----------

    void put(String key, String value) {
        Split s = insert(root, key, value);
        if (s != null) {                              // a raiz dividiu: a árvore ganha um nível
            Internal newRoot = new Internal(nextId++);
            newRoot.keys.add(s.separator());
            newRoot.children.add(root);
            newRoot.children.add(s.right());
            root = newRoot;
            pool.created(newRoot.id);
        }
    }

    private Split insert(Page p, String key, String value) {
        pool.read(p.id);
        int walRecord = key.length() + value.length() + 24;
        if (p.leaf()) {
            Leaf leaf = (Leaf) p;
            int i = Collections.binarySearch(leaf.keys, key);
            if (i >= 0) {                             // atualização no lugar
                leaf.values.set(i, value);
                pool.modify(leaf.id, walRecord);
                return null;
            }
            int pos = -i - 1;
            leaf.keys.add(pos, key);
            leaf.values.add(pos, value);
            pool.modify(leaf.id, walRecord);
            return leaf.keys.size() > leafCapacity ? splitLeaf(leaf, pos == leaf.keys.size() - 1) : null;
        }
        Internal in = (Internal) p;
        int c = childIndex(in, key);
        Split s = insert(in.children.get(c), key, value);
        if (s == null) return null;
        in.keys.add(c, s.separator());
        in.children.add(c + 1, s.right());
        pool.modify(in.id, s.separator().length() + 24);
        return in.keys.size() > internalCapacity ? splitInternal(in) : null;
    }

    private Split splitLeaf(Leaf leaf, boolean insertedAtEnd) {
        splits++;
        leafSplits++;
        Leaf right = new Leaf(nextId++);
        int mid = rightmostSplit && insertedAtEnd && leaf.next == null ? leaf.keys.size() - 1 : leaf.keys.size() / 2;
        right.keys.addAll(leaf.keys.subList(mid, leaf.keys.size()));
        right.values.addAll(leaf.values.subList(mid, leaf.values.size()));
        leaf.keys.subList(mid, leaf.keys.size()).clear();
        leaf.values.subList(mid, leaf.values.size()).clear();
        right.next = leaf.next;
        leaf.next = right;
        pool.created(right.id);
        pool.modify(leaf.id, 64);
        return new Split(right.keys.get(0), right);
    }

    private Split splitInternal(Internal in) {
        splits++;
        Internal right = new Internal(nextId++);
        int mid = in.keys.size() / 2;
        String up = in.keys.get(mid);                  // a separadora do meio SOBE para o pai
        right.keys.addAll(in.keys.subList(mid + 1, in.keys.size()));
        right.children.addAll(in.children.subList(mid + 1, in.children.size()));
        in.keys.subList(mid, in.keys.size()).clear();
        in.children.subList(mid + 1, in.children.size()).clear();
        pool.created(right.id);
        pool.modify(in.id, 64);
        return new Split(up, right);
    }

    /**
     * Remove da folha e só. Páginas não são juntadas: é o que o Postgres faz (o espaço é reaproveitado
     * por inserções futuras na mesma faixa, e o VACUUM só devolve páginas totalmente vazias). O InnoDB
     * junta páginas abaixo de 50% (MERGE_THRESHOLD). Em ambos, a árvore não encolhe sozinha de forma eficiente.
     */
    boolean delete(String key) {
        Leaf leaf = findLeaf(key);
        int i = Collections.binarySearch(leaf.keys, key);
        if (i < 0) return false;
        leaf.keys.remove(i);
        leaf.values.remove(i);
        pool.modify(leaf.id, key.length() + 24);
        return true;
    }

    /**
     * Constrói a árvore de baixo para cima a partir de entradas ordenadas (bulk load), enchendo cada folha
     * até {@code fillFactor}. É o que CREATE INDEX, REINDEX e VACUUM FULL / OPTIMIZE TABLE fazem.
     */
    static BPlusTree bulkLoad(List<Map.Entry<String, String>> sorted, int leafCapacity, int internalCapacity, double fillFactor, BufferPool pool) {
        BPlusTree t = new BPlusTree(leafCapacity, internalCapacity, true, pool);
        int perLeaf = Math.max(1, (int) (leafCapacity * fillFactor));
        List<Page> level = new ArrayList<>();
        Leaf prev = null;
        for (int i = 0; i < sorted.size(); i += perLeaf) {
            Leaf l = new Leaf(t.nextId++);
            for (int j = i; j < Math.min(sorted.size(), i + perLeaf); j++) {
                l.keys.add(sorted.get(j).getKey());
                l.values.add(sorted.get(j).getValue());
            }
            if (prev != null) prev.next = l;
            prev = l;
            level.add(l);
        }
        int perInternal = Math.max(2, (int) (internalCapacity * fillFactor));
        while (level.size() > 1) {
            List<Page> up = new ArrayList<>();
            for (int i = 0; i < level.size(); i += perInternal) {
                Internal in = new Internal(t.nextId++);
                for (int j = i; j < Math.min(level.size(), i + perInternal); j++) {
                    if (j > i) in.keys.add(firstKey(level.get(j)));
                    in.children.add(level.get(j));
                }
                up.add(in);
            }
            level = up;
        }
        if (!level.isEmpty()) t.root = level.get(0);
        return t;
    }

    private static String firstKey(Page p) {
        while (!p.leaf()) p = ((Internal) p).children.get(0);
        return p.keys.get(0);
    }

    // ---------- métricas ----------

    int height() {
        int h = 1;
        for (Page p = root; !p.leaf(); p = ((Internal) p).children.get(0)) h++;
        return h;
    }

    long[] pageCounts() {                             // {folhas, internas}
        long[] c = new long[2];
        count(root, c);
        return c;
    }

    private void count(Page p, long[] c) {
        if (p.leaf()) {
            c[0]++;
            return;
        }
        c[1]++;
        for (Page ch : ((Internal) p).children) count(ch, c);
    }

    /** Ocupação média das folhas (entradas ÷ capacidade). */
    double leafFill() {
        long entries = 0, leaves = 0;
        Leaf l = leftmostLeaf();
        for (; l != null; l = l.next) {
            entries += l.keys.size();
            leaves++;
        }
        return leaves == 0 ? 0 : (double) entries / (leaves * leafCapacity);
    }

    long size() {
        long n = 0;
        for (Leaf l = leftmostLeaf(); l != null; l = l.next) n += l.keys.size();
        return n;
    }

    List<Map.Entry<String, String>> allEntries() {
        List<Map.Entry<String, String>> out = new ArrayList<>();
        for (Leaf l = leftmostLeaf(); l != null; l = l.next) {
            for (int i = 0; i < l.keys.size(); i++) out.add(Map.entry(l.keys.get(i), l.values.get(i)));
        }
        return out;
    }

    private Leaf leftmostLeaf() {
        Page p = root;
        while (!p.leaf()) p = ((Internal) p).children.get(0);
        return (Leaf) p;
    }

    /** Árvore por níveis, para árvores pequenas: [b d] / [a] [b c] [d e]. */
    List<String> render() {
        List<String> lines = new ArrayList<>();
        List<Page> level = List.of(root);
        while (!level.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            List<Page> next = new ArrayList<>();
            for (Page p : level) {
                sb.append("[").append(String.join(" ", p.keys)).append("] ");
                if (!p.leaf()) next.addAll(((Internal) p).children);
            }
            lines.add(sb.toString().trim());
            level = next;
        }
        return lines;
    }
}
