package systemdesign.partitioning.paxos;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Proposer de Paxos de decisão única, falando com os acceptors pela rede simulada.
 *
 *   Fase 1: escolhe um número de proposta n maior que todos que já viu (rodada.id, único por proposer)
 *           e manda prepare(n). Espera promessas de uma MAIORIA.
 *   Regra-chave: se alguma promessa trouxer um valor já aceito, propõe o valor aceito de MAIOR número,
 *           e não o próprio. É isso que impede que um valor já escolhido seja trocado.
 *   Fase 2: manda accept(n, v). Com aceites de uma maioria, v está escolhido.
 *
 * Recusa (alguém prometeu um número maior) ou timeout: tenta de novo com um número maior, depois de
 * {@link Retry#IMMEDIATE} (nenhuma espera: dois proposers podem se atropelar para sempre) ou
 * {@link Retry#RANDOM_BACKOFF} (espera aleatória: um deles acaba passando).
 */
final class Proposer {

    enum Retry { IMMEDIATE, RANDOM_BACKOFF }

    final String name;
    final int id;
    final String myValue;
    private final Net net;
    private final List<Acceptor> acceptors;
    private final Learner learner;
    boolean useRule = true;
    Retry retry = Retry.RANDOM_BACKOFF;
    double timeoutMs = 60, backoffMaxMs = 40;

    private long maxRoundSeen;
    private long ballot = -1;
    private int phase;
    private final List<Acceptor.Promise> promises = new ArrayList<>();
    private final Set<String> acks = new HashSet<>();
    boolean done;
    int rounds;
    String decided;
    double decidedAt = -1;

    Proposer(String name, int id, String myValue, Net net, List<Acceptor> acceptors, Learner learner) {
        this.name = name;
        this.id = id;
        this.myValue = myValue;
        this.net = net;
        this.acceptors = acceptors;
        this.learner = learner;
    }

    int majority() {
        return acceptors.size() / 2 + 1;
    }

    void start() {
        newRound();
    }

    private void newRound() {
        if (done) return;
        if (net.isDown(name)) {
            net.after(timeoutMs, this::newRound);
            return;
        }
        rounds++;
        maxRoundSeen++;
        long b = maxRoundSeen * 10 + id;
        ballot = b;
        phase = 1;
        promises.clear();
        acks.clear();
        net.log(name + " começa a proposta " + Acceptor.ballot(b));
        for (Acceptor a : acceptors) {
            net.send(name, a.name, "prepare(" + Acceptor.ballot(b) + ")", () -> {
                Acceptor.Promise p = a.prepare(b);
                if (p.ok()) {
                    net.send(a.name, name, "promessa(" + Acceptor.ballot(b) + ", aceito " + (p.acceptedValue() == null ? "nada" : Acceptor.ballot(p.acceptedBallot()) + "=" + p.acceptedValue()) + ")",
                            () -> onPromise(b, p));
                } else {
                    net.send(a.name, name, "recusa(prometi " + Acceptor.ballot(p.promised()) + ")", () -> onNack(b, p.promised()));
                }
            });
        }
        net.after(timeoutMs, () -> {
            if (!done && ballot == b) {
                net.log(name + ": timeout na proposta " + Acceptor.ballot(b));
                retryLater(b);
            }
        });
    }

    private void onPromise(long b, Acceptor.Promise p) {
        if (b != ballot || phase != 1) return;
        promises.add(p);
        if (promises.size() < majority()) return;
        phase = 2;
        String v = myValue;
        if (useRule) {
            long best = -1;
            for (Acceptor.Promise q : promises) {
                if (q.acceptedValue() != null && q.acceptedBallot() > best) {
                    best = q.acceptedBallot();
                    v = q.acceptedValue();               // adota o valor aceito de maior número
                }
            }
        }
        String value = v;
        net.log(name + ": maioria prometeu " + Acceptor.ballot(b) + " → propõe " + value + (value.equals(myValue) ? "" : " (adotado de uma promessa)"));
        for (Acceptor a : acceptors) {
            net.send(name, a.name, "accept(" + Acceptor.ballot(b) + ", " + value + ")", () -> {
                if (a.accept(b, value)) {
                    net.send(a.name, name, "aceito(" + Acceptor.ballot(b) + ")", () -> onAccepted(b, a.name, value));
                    net.send(a.name, "learner", "aceito(" + Acceptor.ballot(b) + ", " + value + ")", () -> learner.onAccepted(a.name, b, value, net.now));
                } else {
                    net.send(a.name, name, "recusa(prometi " + Acceptor.ballot(a.promised) + ")", () -> onNack(b, a.promised));
                }
            });
        }
    }

    private void onAccepted(long b, String from, String value) {
        if (done || b != ballot || phase != 2) return;
        acks.add(from);
        if (acks.size() >= majority()) {
            done = true;
            decided = value;
            decidedAt = net.now;
            net.log(name + ": maioria aceitou " + Acceptor.ballot(b) + " → " + value + " ESCOLHIDO");
        }
    }

    private void onNack(long b, long promised) {
        maxRoundSeen = Math.max(maxRoundSeen, promised / 10);
        if (b == ballot) retryLater(b);
    }

    private void retryLater(long b) {
        if (done || b != ballot) return;
        ballot = -1;                                    // abandona esta proposta; ignora respostas atrasadas
        double wait = retry == Retry.IMMEDIATE ? 0 : net.rng.nextDouble() * backoffMaxMs;
        net.after(wait, this::newRound);
    }
}
