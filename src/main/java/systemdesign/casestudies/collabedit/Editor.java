package systemdesign.casestudies.collabedit;

import java.util.ArrayList;
import java.util.List;

/** Uma interface comum para dirigir os três algoritmos com a mesma carga de edições. */
interface Editor {

    int sites();

    int length(int site);

    void insert(int site, int pos, char c);

    void delete(int site, int pos);

    String text(int site);

    String name();

    default boolean converged() {
        String first = text(0);
        for (int i = 1; i < sites(); i++) if (!text(i).equals(first)) return false;
        return true;
    }

    // ---------------------------------------------------------------------------------------

    final class Naive implements Editor {
        final NaiveSystem sys;

        Naive(Net net, String initial, int n, double latency) {
            sys = new NaiveSystem(net, initial, n, latency);
        }

        public int sites() { return sys.docs.size(); }
        public int length(int s) { return sys.doc(s).length(); }
        public void insert(int s, int pos, char c) { sys.local(s, Op.ins(pos, c, s)); }
        public void delete(int s, int pos) { sys.local(s, Op.del(pos, s)); }
        public String text(int s) { return sys.doc(s).toString(); }
        public String name() { return "ingênuo (posição como veio)"; }
    }

    final class Ot implements Editor {
        final OtSystem sys;

        Ot(Net net, String initial, double... latency) {
            sys = new OtSystem(net, initial, latency);
        }

        public int sites() { return sys.clients.size(); }
        public int length(int s) { return sys.clients.get(s).doc.length(); }
        public void insert(int s, int pos, char c) { sys.clients.get(s).local(Op.ins(pos, c, s)); }
        public void delete(int s, int pos) { sys.clients.get(s).local(Op.del(pos, s)); }
        public String text(int s) { return sys.clients.get(s).doc.toString(); }
        public String name() { return "OT com servidor"; }

        @Override
        public boolean converged() {
            return Editor.super.converged() && text(0).equals(sys.serverDoc.toString());
        }
    }

    /** RGA ponto a ponto: cada réplica manda as próprias operações direto para as outras, sem servidor. */
    final class Crdt implements Editor {
        final Net net;
        final double[] latency;
        final List<Rga> replicas = new ArrayList<>();

        Crdt(Net net, String initial, double... latency) {
            this.net = net;
            this.latency = latency;
            Rga seed = new Rga(99);                       // o texto inicial vem de um "autor" comum a todos
            List<Rga.RgaOp> init = new ArrayList<>();
            for (int i = 0; i < initial.length(); i++) init.add(seed.localInsert(i, initial.charAt(i)));
            for (int i = 0; i < latency.length; i++) {
                Rga r = new Rga(i);
                init.forEach(r::receive);
                replicas.add(r);
            }
        }

        void broadcast(int from, Rga.RgaOp op) {
            for (int j = 0; j < replicas.size(); j++) {
                if (j == from) continue;
                Rga to = replicas.get(j);
                net.send(from, j, latency[from], () -> to.receive(op));
            }
        }

        public int sites() { return replicas.size(); }
        public int length(int s) { return replicas.get(s).visibleLength(); }
        public void insert(int s, int pos, char c) { broadcast(s, replicas.get(s).localInsert(pos, c)); }
        public void delete(int s, int pos) { broadcast(s, replicas.get(s).localDelete(pos)); }
        public String text(int s) { return replicas.get(s).text(); }
        public String name() { return "CRDT RGA (sem servidor)"; }
    }
}
