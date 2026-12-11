package systemdesign.casestudies.collabedit;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Operational Transformation com servidor central (o modelo do Jupiter e do Google Docs, simplificado).
 *
 * SERVIDOR: guarda o log de operações em ordem (a revisão é a posição no log). Uma operação chega
 * dizendo "fiz isto vendo a revisão r". O servidor a transforma contra tudo que entrou no log depois
 * de r, aplica, grava e repassa aos outros. A ordem do log é a ordem oficial.
 *
 * CLIENTE: aplica a própria edição na hora (latência zero para quem digita) e manda ao servidor uma
 * operação por vez, esperando o ack; as outras ficam numa fila. Quando chega uma operação de outro,
 * ela é transformada contra a que está em voo e contra a fila (e elas contra ela), e só então aplicada.
 * Sistemas reais juntam (compõem) a fila numa operação só; aqui ela segue uma por ida e volta.
 */
final class OtSystem {

    final Net net;
    final double[] latency;                 // latência de cada cliente até o servidor
    final List<Client> clients = new ArrayList<>();
    final StringBuilder serverDoc;
    final List<Op> log = new ArrayList<>();
    long transforms;
    static final int SERVER = -1;

    OtSystem(Net net, String initial, double... latency) {
        this.net = net;
        this.latency = latency;
        this.serverDoc = new StringBuilder(initial);
        for (int i = 0; i < latency.length; i++) clients.add(new Client(i, initial));
    }

    private void serverReceive(int from, int baseRev, Op op) {
        for (int i = baseRev; i < log.size(); i++) {
            op = Op.transform(op, log.get(i));
            transforms++;
        }
        op.applyTo(serverDoc);
        log.add(op);
        int rev = log.size();
        Op applied = op;
        for (Client c : clients) {
            if (c.id == from) net.send(SERVER, c.id, latency[c.id], c::ack);
            else net.send(SERVER, c.id, latency[c.id], () -> c.remote(applied));
        }
    }

    final class Client {
        final int id;
        final StringBuilder doc;
        int rev;
        Op inflight;
        final Deque<Op> queue = new ArrayDeque<>();
        int maxQueue;
        /** Cursor de quem digita: anda com as próprias inserções e é ajustado pelas dos outros. */
        int cursor;

        Client(int id, String initial) {
            this.id = id;
            this.doc = new StringBuilder(initial);
        }

        void local(Op op) {
            op.applyTo(doc);                                    // quem digita vê na hora
            if (inflight == null) sendNow(op);
            else {
                queue.addLast(op);
                maxQueue = Math.max(maxQueue, queue.size());
            }
        }

        private void sendNow(Op op) {
            inflight = op;
            int base = rev;
            net.send(id, SERVER, latency[id], () -> serverReceive(id, base, op));
        }

        void remote(Op o) {
            if (inflight != null) {
                Op o2 = Op.transform(o, inflight);
                inflight = Op.transform(inflight, o);
                o = o2;
                transforms += 2;
            }
            List<Op> updated = new ArrayList<>(queue.size());
            for (Op p : queue) {
                Op o2 = Op.transform(o, p);
                updated.add(Op.transform(p, o));
                o = o2;
                transforms += 2;
            }
            queue.clear();
            queue.addAll(updated);
            o.applyTo(doc);
            if (o.kind() == Op.INS && o.pos() < cursor) cursor++;
            else if (o.kind() == Op.DEL && o.pos() < cursor) cursor--;
            rev++;
        }

        void ack() {
            rev++;
            inflight = null;
            Op next = queue.pollFirst();
            if (next != null) sendNow(next);
        }

        boolean idle() {
            return inflight == null && queue.isEmpty();
        }
    }
}
