package systemdesign.partitioning.paxos;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Learner: descobre o que foi escolhido. Um valor está escolhido quando uma MAIORIA de acceptors aceitou
 * a mesma proposta (mesmo número). É também o verificador de segurança: se dois valores diferentes forem
 * escolhidos, {@link #chosen} fica com mais de um elemento.
 */
final class Learner {

    private final int majority;
    private final Map<Long, Map<String, String>> votes = new HashMap<>();
    private final Set<Long> chosenBallots = new LinkedHashSet<>();
    final Set<String> chosen = new LinkedHashSet<>();
    double firstChosenAt = -1;

    Learner(int acceptors) {
        this.majority = acceptors / 2 + 1;
    }

    void onAccepted(String acceptor, long ballot, String value, double now) {
        Map<String, String> v = votes.computeIfAbsent(ballot, k -> new HashMap<>());
        v.put(acceptor, value);
        if (v.size() >= majority && chosenBallots.add(ballot)) {
            chosen.add(value);
            if (firstChosenAt < 0) firstChosenAt = now;
        }
    }

    boolean safe() {
        return chosen.size() <= 1;
    }
}
