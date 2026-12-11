package systemdesign.casestudies.collabedit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * CRDT de sequência RGA (Replicated Growable Array), uma réplica.
 *
 * Cada caractere ganha um id único e imutável: (contador de Lamport, site). Inserir não diz "na posição 7",
 * diz "depois do caractere de id X". Apagar marca o caractere como tombstone (ele continua na lista,
 * invisível, porque outra réplica ainda pode inserir "depois dele").
 *
 * Inserções concorrentes depois do mesmo caractere são ordenadas pelo id (maior primeiro): ao integrar,
 * pula-se os vizinhos com id maior. Como a regra só depende dos ids, toda réplica chega à mesma ordem,
 * em qualquer ordem de chegada, sem servidor. Operações que chegam antes da que referenciam esperam
 * num buffer (entrega causal).
 */
final class Rga {

    record Id(long counter, int site) implements Comparable<Id> {
        public int compareTo(Id o) {
            return counter != o.counter ? Long.compare(counter, o.counter) : Integer.compare(site, o.site);
        }
    }

    sealed interface RgaOp permits Ins, Del {
    }

    record Ins(Id id, Id after, char ch) implements RgaOp {
    }

    record Del(Id id) implements RgaOp {
    }

    static final class Elem {
        final Id id;
        final char ch;
        boolean deleted;

        Elem(Id id, char ch) {
            this.id = id;
            this.ch = ch;
        }
    }

    final int site;
    final List<Elem> list = new ArrayList<>();
    private final Map<Id, Elem> byId = new HashMap<>();
    private final List<RgaOp> buffer = new ArrayList<>();
    private long clock;
    int maxBuffered;

    Rga(int site) {
        this.site = site;
    }

    // ---------- edição local ----------

    Ins localInsert(int visiblePos, char ch) {
        Id after = visiblePos == 0 ? null : visibleElem(visiblePos - 1).id;
        Ins op = new Ins(new Id(++clock, site), after, ch);
        integrate(op);
        return op;
    }

    /** Insere logo depois de um caractere conhecido (o cursor "grudado" no último caractere digitado). */
    Ins insertAfter(Id after, char ch) {
        Ins op = new Ins(new Id(++clock, site), after, ch);
        integrate(op);
        return op;
    }

    Id idAtVisible(int pos) {
        return visibleElem(pos).id;
    }

    Del localDelete(int visiblePos) {
        Elem e = visibleElem(visiblePos);
        e.deleted = true;
        return new Del(e.id);
    }

    // ---------- operações remotas ----------

    void receive(RgaOp op) {
        if (!ready(op)) {
            buffer.add(op);
            maxBuffered = Math.max(maxBuffered, buffer.size());
            return;
        }
        apply(op);
        boolean progress = true;
        while (progress) {                       // o que esperava por esta operação pode entrar agora
            progress = false;
            for (Iterator<RgaOp> it = buffer.iterator(); it.hasNext(); ) {
                RgaOp b = it.next();
                if (ready(b)) {
                    it.remove();
                    apply(b);
                    progress = true;
                }
            }
        }
    }

    private boolean ready(RgaOp op) {
        return op instanceof Ins i ? (i.after() == null || byId.containsKey(i.after())) : byId.containsKey(((Del) op).id());
    }

    private void apply(RgaOp op) {
        if (op instanceof Ins i) {
            if (!byId.containsKey(i.id())) integrate(i);
        } else {
            byId.get(((Del) op).id()).deleted = true;
        }
    }

    private void integrate(Ins op) {
        int idx = op.after() == null ? 0 : list.indexOf(byId.get(op.after())) + 1;
        while (idx < list.size() && list.get(idx).id.compareTo(op.id()) > 0) idx++;   // concorrentes mais novos ficam antes
        Elem e = new Elem(op.id(), op.ch());
        list.add(idx, e);
        byId.put(op.id(), e);
        clock = Math.max(clock, op.id().counter());
    }

    // ---------- leitura ----------

    String text() {
        StringBuilder sb = new StringBuilder();
        for (Elem e : list) if (!e.deleted) sb.append(e.ch);
        return sb.toString();
    }

    int visibleLength() {
        int n = 0;
        for (Elem e : list) if (!e.deleted) n++;
        return n;
    }

    private Elem visibleElem(int pos) {
        int seen = 0;
        for (Elem e : list) {
            if (e.deleted) continue;
            if (seen++ == pos) return e;
        }
        throw new IndexOutOfBoundsException(pos);
    }

    long tombstones() {
        return list.stream().filter(e -> e.deleted).count();
    }

    /** Bytes por elemento guardado: contador (8) + site (4) + caractere (2) + flag de apagado (1). */
    static final int BYTES_PER_ELEM = 15;
}
