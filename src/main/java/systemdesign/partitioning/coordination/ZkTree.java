package systemdesign.partitioning.coordination;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A máquina de estados replicada: uma árvore de nós (znodes), como um sistema de arquivos pequeno.
 *
 * Cada nó guarda dados curtos e metadados:
 *  - version: quantas vezes os dados mudaram (escrita condicional compara com ela);
 *  - czxid / mzxid: número da transação que criou / mudou por último o nó. O zxid é global e só cresce:
 *    toda escrita no serviço recebe o próximo, na ordem em que o líder as aceitou;
 *  - ephemeralOwner: a sessão dona do nó efêmero (0 = persistente). O nó some quando a sessão expira;
 *  - cseq: contador para os filhos sequenciais (o servidor acrescenta 0000000007 ao nome).
 *
 * O líder valida cada escrita e a transforma numa operação já resolvida (com o nome final do nó
 * sequencial e o zxid). Os seguidores só aplicam essas operações, na mesma ordem: por isso chegam ao
 * mesmo estado.
 */
final class ZkTree {

    static final class Znode {
        String data;
        int version;
        long czxid, mzxid;
        long ephemeralOwner;
        int cseq;

        Znode copy() {
            Znode z = new Znode();
            z.data = data;
            z.version = version;
            z.czxid = czxid;
            z.mzxid = mzxid;
            z.ephemeralOwner = ephemeralOwner;
            z.cseq = cseq;
            return z;
        }
    }

    /** Operações já resolvidas pelo líder: o que vai para o log replicado. */
    sealed interface Op permits Create, SetData, Delete {
        long zxid();
    }

    record Create(long zxid, String path, String data, long ephemeralOwner) implements Op {
    }

    record SetData(long zxid, String path, String data) implements Op {
    }

    record Delete(long zxid, String path) implements Op {
    }

    final TreeMap<String, Znode> nodes = new TreeMap<>();
    long lastZxid;

    ZkTree() {
        nodes.put("/", new Znode());
    }

    void apply(Op op) {
        switch (op) {
            case Create c -> {
                Znode z = new Znode();
                z.data = c.data();
                z.czxid = z.mzxid = c.zxid();
                z.ephemeralOwner = c.ephemeralOwner();
                nodes.put(c.path(), z);
                Znode parent = nodes.get(parent(c.path()));
                if (parent != null) parent.cseq++;
            }
            case SetData s -> {
                Znode z = nodes.get(s.path());
                z.data = s.data();
                z.version++;
                z.mzxid = s.zxid();
            }
            case Delete d -> nodes.remove(d.path());
        }
        lastZxid = op.zxid();
    }

    /** Filhos diretos de {@code path}, em ordem de nome (para nós sequenciais, ordem de criação). */
    List<String> children(String path) {
        String prefix = path.equals("/") ? "/" : path + "/";
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Znode> e : nodes.tailMap(prefix, false).entrySet()) {
            String k = e.getKey();
            if (!k.startsWith(prefix)) break;
            String rest = k.substring(prefix.length());
            if (!rest.isEmpty() && rest.indexOf('/') < 0) out.add(rest);
        }
        return out;
    }

    static String parent(String path) {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }
}
