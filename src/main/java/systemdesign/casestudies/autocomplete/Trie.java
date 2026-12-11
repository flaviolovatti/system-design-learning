package systemdesign.casestudies.autocomplete;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Trie (árvore de prefixos) das buscas, com duas formas de responder "as k mais populares que começam com p":
 *
 *  - {@link #scanSubtree}: desce até o nó do prefixo e percorre TODA a subárvore abaixo dele, guardando
 *    as k maiores. Simples, mas o prefixo "c" tem dezenas de milhares de buscas embaixo.
 *  - {@link #topK}: cada nó já guarda as k mais populares da sua subárvore, calculadas na construção.
 *    A consulta só desce |p| nós e devolve a lista pronta. Custa memória (k ids por nó) e torna a
 *    atualização mais cara: uma busca nova mexe nas listas de todos os nós do caminho.
 *
 * As buscas são ids (int) num vetor de textos; as contagens ficam num long[] à parte.
 */
final class Trie {

    static final class Node {
        char[] keys = new char[0];
        Node[] kids = new Node[0];
        int terminal = -1;          // id da busca que termina aqui, ou -1
        int[] top = new int[0];     // ids da subárvore, do mais para o menos popular
    }

    /** Resultado de uma consulta e quanto ela custou. */
    record Result(List<Integer> ids, long work) {
    }

    final Node root = new Node();
    final String[] text;
    final long[] count;
    private final int k;
    long nodes = 1, topEntries;

    Trie(String[] text, long[] count, int k) {
        this.text = text;
        this.count = count;
        this.k = k;
    }

    /** Monta a trie com as buscas que têm contagem > 0 (ou todas, se includeZero) e pré-calcula os top-k. */
    static Trie build(String[] text, long[] count, int k, java.util.function.IntPredicate keep) {
        Trie t = new Trie(text, count, k);
        for (int id = 0; id < text.length; id++) if (count[id] > 0 && keep.test(id)) t.insert(id);
        t.computeTop(t.root);
        return t;
    }

    void insert(int id) {
        Node n = root;
        String s = text[id];
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            Node next = child(n, c);
            if (next == null) next = addChild(n, c);
            n = next;
        }
        n.terminal = id;
    }

    private Node child(Node n, char c) {
        for (int i = 0; i < n.keys.length; i++) if (n.keys[i] == c) return n.kids[i];
        return null;
    }

    private Node addChild(Node n, char c) {
        int len = n.keys.length;
        n.keys = Arrays.copyOf(n.keys, len + 1);
        n.kids = Arrays.copyOf(n.kids, len + 1);
        n.keys[len] = c;
        n.kids[len] = new Node();
        nodes++;
        return n.kids[len];
    }

    private int compare(int a, int b) {
        int c = Long.compare(count[b], count[a]);
        return c != 0 ? c : text[a].compareTo(text[b]);
    }

    /** Pós-ordem: o top-k de um nó é o melhor entre o próprio terminal e os top-k dos filhos. */
    private void computeTop(Node n) {
        List<Integer> cand = new ArrayList<>();
        if (n.terminal >= 0) cand.add(n.terminal);
        for (Node c : n.kids) {
            computeTop(c);
            for (int id : c.top) cand.add(id);
        }
        cand.sort(this::compare);
        int m = Math.min(k, cand.size());
        n.top = new int[m];
        for (int i = 0; i < m; i++) n.top[i] = cand.get(i);
        topEntries += m;
    }

    Node find(String prefix, long[] steps) {
        Node n = root;
        for (int i = 0; i < prefix.length() && n != null; i++) {
            n = child(n, prefix.charAt(i));
            steps[0]++;
        }
        return n;
    }

    /** Desce até o prefixo e devolve a lista pré-calculada. Trabalho = nós descidos. */
    Result topK(String prefix, int want) {
        long[] steps = {0};
        Node n = find(prefix, steps);
        List<Integer> out = new ArrayList<>();
        if (n != null) for (int i = 0; i < Math.min(want, n.top.length); i++) out.add(n.top[i]);
        return new Result(out, steps[0]);
    }

    /** Desce até o prefixo e percorre a subárvore inteira. Trabalho = nós descidos + nós visitados. */
    Result scanSubtree(String prefix, int want) {
        long[] steps = {0};
        Node start = find(prefix, steps);
        if (start == null) return new Result(List.of(), steps[0]);
        PriorityQueue<Integer> heap = new PriorityQueue<>((a, b) -> compare(b, a));   // o pior no topo
        ArrayList<Node> stack = new ArrayList<>();
        stack.add(start);
        long visited = 0;
        while (!stack.isEmpty()) {
            Node n = stack.remove(stack.size() - 1);
            visited++;
            if (n.terminal >= 0) {
                heap.add(n.terminal);
                if (heap.size() > want) heap.poll();
            }
            for (Node c : n.kids) stack.add(c);
        }
        List<Integer> out = new ArrayList<>(heap);
        out.sort(this::compare);
        return new Result(out, steps[0] + visited);
    }

    /**
     * Atualização em tempo real: soma {@code delta} à busca e corrige o top-k de cada nó do caminho.
     * Devolve quantos nós tiveram a lista alterada (o custo de manter os top-k ao vivo).
     */
    int increment(int id, long delta) {
        count[id] += delta;
        String s = text[id];
        Node n = root;
        int changed = 0;
        for (int i = 0; i <= s.length(); i++) {
            if (fixTop(n, id)) changed++;
            if (i == s.length()) break;
            Node next = child(n, s.charAt(i));
            if (next == null) { next = addChild(n, s.charAt(i)); }
            n = next;
        }
        if (n.terminal < 0) n.terminal = id;
        return changed;
    }

    /** Coloca {@code id} na posição certa do top-k do nó (só sobe: a contagem só cresce). */
    private boolean fixTop(Node n, int id) {
        int pos = -1;
        boolean inserted = false;
        for (int i = 0; i < n.top.length; i++) if (n.top[i] == id) { pos = i; break; }
        if (pos < 0) {
            inserted = true;
            if (n.top.length < k) {
                n.top = Arrays.copyOf(n.top, n.top.length + 1);
                pos = n.top.length - 1;
                n.top[pos] = id;
                topEntries++;
            } else if (compare(id, n.top[n.top.length - 1]) < 0) {
                pos = n.top.length - 1;
                n.top[pos] = id;
            } else {
                return false;
            }
        }
        boolean moved = false;
        while (pos > 0 && compare(n.top[pos], n.top[pos - 1]) < 0) {
            int tmp = n.top[pos]; n.top[pos] = n.top[pos - 1]; n.top[pos - 1] = tmp;
            pos--;
            moved = true;
        }
        return moved || inserted;
    }
}
