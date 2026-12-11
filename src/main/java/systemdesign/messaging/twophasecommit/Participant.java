package systemdesign.messaging.twophasecommit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Participante (resource manager): um banco ou serviço que guarda parte dos dados da transação.
 *
 * Fase 1 (PREPARE): confere se consegue fazer a sua parte, TRAVA os dados, grava PREPARED no log
 * durável e só então vota SIM. A partir daí perdeu a autonomia: prometeu que, se o coordenador
 * mandar COMMIT, vai conseguir aplicar, mesmo depois de um crash. Não pode mais desistir sozinho.
 *
 * Fase 2 (COMMIT/ABORT): aplica ou descarta, grava no log, solta os locks e confirma.
 *
 * Antes de votar SIM, pode abortar sozinho a qualquer momento (votar NÃO ou simplesmente não responder).
 * Depois de votar SIM e antes de saber a decisão, está EM DÚVIDA: segura os locks e pergunta.
 */
final class Participant {

    record Op(String key, int delta) {
    }

    final String name;
    private final Sim sim;
    final Map<String, Integer> data = new TreeMap<>();
    /** Log durável: sobrevive a crash. Cada registro: {tipo, tx, chave, delta}. */
    final List<String[]> log = new ArrayList<>();
    private final Map<String, String> locks = new HashMap<>();     // chave → tx (memória)
    private final Map<String, Op> prepared = new HashMap<>();      // tx → op (memória)
    private final Map<String, Double> lockedAt = new HashMap<>();
    final List<Double> lockHoldMs = new ArrayList<>();
    /** Endereços dos coordenadores (configuração). */
    final Map<String, Coordinator> coordinators = new HashMap<>();
    private final Map<String, Coordinator> coordOf = new HashMap<>();   // tx → quem coordena (memória; também vai no log)
    List<Participant> peers = List.of();
    boolean cooperativeTermination;
    /** Para a demo: cai logo depois de gravar PREPARED e votar SIM. */
    boolean crashAfterVote;

    Participant(String name, Sim sim) {
        this.name = name;
        this.sim = sim;
        sim.register(name);
    }

    // ---------- fase 1 ----------

    void prepare(String tx, Op op, Coordinator c) {
        coordinators.put(c.name, c);
        coordOf.put(tx, c);
        String holder = locks.get(op.key());
        if (holder != null && !holder.equals(tx)) {
            vote(tx, false, op.key() + " travada pela " + holder);
            return;
        }
        if (data.getOrDefault(op.key(), 0) + op.delta() < 0) {
            vote(tx, false, op.key() + " insuficiente (" + data.getOrDefault(op.key(), 0) + ")");
            return;
        }
        locks.put(op.key(), tx);                                   // trava ANTES de prometer
        prepared.put(tx, op);
        lockedAt.put(tx, sim.now);
        sim.fsync(name, "PREPARED " + tx + " (" + op.key() + " " + signed(op.delta()) + ")", () -> {
            log.add(new String[]{"PREPARED", tx, op.key(), String.valueOf(op.delta()), c.name});
            vote(tx, true, null);
            if (crashAfterVote) crash();
        });
    }

    private void vote(String tx, boolean yes, String reason) {
        Coordinator c = coordOf.get(tx);
        sim.send(name, c.name, yes ? "voto SIM (" + tx + ")" : "voto NÃO (" + tx + ": " + reason + ")",
                () -> c.vote(tx, name, yes));
    }

    // ---------- fase 2 ----------

    /** Decisão vinda de um coordenador: guarda quem mandou, para saber a quem confirmar (mesmo sem ter recebido o PREPARE). */
    void decision(String tx, boolean commit, Coordinator from) {
        coordOf.putIfAbsent(tx, from);
        decision(tx, commit);
    }

    void decision(String tx, boolean commit) {
        Op op = prepared.get(tx);
        if (op == null) {                                          // já resolvida (ou nunca preparada): só confirma
            ack(tx);
            return;
        }
        prepared.remove(tx);                                       // evita aplicar duas vezes enquanto o fsync roda
        sim.fsync(name, (commit ? "COMMIT " : "ABORT ") + tx, () -> {
            log.add(new String[]{commit ? "COMMIT" : "ABORT", tx, op.key(), String.valueOf(op.delta())});
            if (commit) data.merge(op.key(), op.delta(), Integer::sum);
            locks.remove(op.key());
            Double since = lockedAt.remove(tx);
            if (since != null) lockHoldMs.add(sim.now - since);
            ack(tx);
        });
    }

    private void ack(String tx) {
        Coordinator c = coordOf.get(tx);
        if (c != null) sim.send(name, c.name, "ack (" + tx + ")", () -> c.ack(tx, name));
    }

    // ---------- crash e recuperação ----------

    void crash() {
        sim.setUp(name, false);
        sim.log("✕ " + name + " CAI (perde locks e estado em memória; o log fica)");
        locks.clear();
        prepared.clear();
        coordOf.clear();
    }

    void recover() {
        sim.setUp(name, true);
        Map<String, String[]> pending = new HashMap<>();
        for (String[] r : log) {
            if (r[0].equals("PREPARED")) pending.put(r[1], r);
            else pending.remove(r[1]);
        }
        sim.log("↻ " + name + " volta e relê o log: " + (pending.isEmpty() ? "nada pendente" : "EM DÚVIDA sobre " + pending.keySet()));
        for (String[] r : pending.values()) {
            Op op = new Op(r[2], Integer.parseInt(r[3]));
            coordOf.put(r[1], coordinators.get(r[4]));
            locks.put(op.key(), r[1]);                             // os locks voltam: a promessa continua valendo
            prepared.put(r[1], op);
            lockedAt.putIfAbsent(r[1], sim.now);
            askAboutDecision(r[1]);
        }
    }

    /** Em dúvida: pergunta ao coordenador (e, com terminação cooperativa, aos outros participantes) a cada 1 s. */
    void askAboutDecision(String tx) {
        if (!sim.isUp(name) || !prepared.containsKey(tx)) return;
        Coordinator c = coordOf.get(tx);
        sim.send(name, c.name, "qual a decisão da " + tx + "?", () -> c.query(tx, this));
        if (cooperativeTermination) {
            for (Participant p : peers) {
                sim.send(name, p.name, "você sabe a decisão da " + tx + "?", () -> p.peerQuery(tx, this));
            }
        }
        sim.after(1000, () -> askAboutDecision(tx));
    }

    /** Um par em dúvida pergunta. Se este participante sabe a decisão, responde; senão, não ajuda. */
    void peerQuery(String tx, Participant asker) {
        String outcome = outcomeInLog(tx);
        if (outcome != null) {
            sim.send(name, asker.name, outcome + " (" + tx + ")", () -> asker.decision(tx, outcome.equals("COMMIT")));
        } else if (prepared.containsKey(tx)) {
            sim.send(name, asker.name, "também estou em dúvida (" + tx + ")", () -> { });
        }
    }

    String outcomeInLog(String tx) {
        for (String[] r : log) if (r[1].equals(tx) && !r[0].equals("PREPARED")) return r[0];
        return null;
    }

    boolean inDoubt(String tx) {
        return prepared.containsKey(tx) && outcomeInLog(tx) == null;
    }

    boolean isLocked(String key) {
        return locks.containsKey(key);
    }

    static String signed(int d) {
        return d >= 0 ? "+" + d : String.valueOf(d);
    }
}
