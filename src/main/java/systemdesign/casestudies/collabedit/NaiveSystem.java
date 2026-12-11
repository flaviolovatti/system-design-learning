package systemdesign.casestudies.collabedit;

import java.util.ArrayList;
import java.util.List;

/**
 * O jeito ingênuo: cada editor aplica a própria edição e manda a operação, com a posição que viu, para
 * os outros, que a aplicam na mesma posição na ordem em que chega. Funciona com uma pessoa só; com duas
 * editando ao mesmo tempo, as posições já não apontam para o mesmo lugar e as cópias divergem.
 */
final class NaiveSystem {

    final Net net;
    final double latency;
    final List<StringBuilder> docs = new ArrayList<>();

    NaiveSystem(Net net, String initial, int n, double latency) {
        this.net = net;
        this.latency = latency;
        for (int i = 0; i < n; i++) docs.add(new StringBuilder(initial));
    }

    void local(int site, Op op) {
        op.applyTo(docs.get(site));
        for (int j = 0; j < docs.size(); j++) {
            if (j == site) continue;
            int to = j;
            net.send(site, to, latency, () -> op.applyNaively(docs.get(to)));
        }
    }

    StringBuilder doc(int site) {
        return docs.get(site);
    }
}
