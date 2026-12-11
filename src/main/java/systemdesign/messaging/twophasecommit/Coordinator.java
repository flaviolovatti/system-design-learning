package systemdesign.messaging.twophasecommit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Coordenador (transaction manager).
 *
 *   Fase 1: manda PREPARE a todos e espera os votos (com timeout).
 *   Decisão: todos SIM → COMMIT; qualquer NÃO ou timeout → ABORT.
 *   O PONTO DE COMMIT é gravar a decisão no log durável. Antes disso a transação pode abortar;
 *   depois, ela VAI acontecer, mesmo que o coordenador caia: ao voltar, ele relê o log e reenvia.
 *   Fase 2: manda a decisão a todos e reenvia até cada um confirmar. Só então grava END.
 *
 * "Presumed abort": se o coordenador não tem nenhum registro de uma transação, a resposta é ABORT.
 * Por isso ele não precisa gravar nada antes de decidir, e um ABORT não precisa ser durável.
 */
final class Coordinator {

    enum CrashPoint {
        NONE,
        /** Recebeu todos os votos SIM e cai antes de gravar a decisão. */
        BEFORE_DECISION,
        /** Grava COMMIT, manda para o primeiro participante e cai. */
        AFTER_DECISION_PARTIAL
    }

    private static final class Tx {
        final Map<Participant, Participant.Op> ops;
        final Map<String, Boolean> votes = new HashMap<>();
        final Set<String> acks = new TreeSet<>();
        final Consumer<Boolean> onDone;
        final double startedAt;
        Boolean decision;

        Tx(Map<Participant, Participant.Op> ops, Consumer<Boolean> onDone, double startedAt) {
            this.ops = ops;
            this.onDone = onDone;
            this.startedAt = startedAt;
        }
    }

    final String name;
    private final Sim sim;
    private final Map<String, Tx> txs = new HashMap<>();             // memória
    /** Log durável: {DECISION, tx, COMMIT|ABORT, participantes...} e {END, tx}. */
    final List<String[]> log = new ArrayList<>();
    private final Map<String, List<Participant>> participantsOf = new HashMap<>();   // memória
    /** Endereços dos participantes (configuração, não estado): para achar quem está num registro do log. */
    private final Map<String, Participant> directory = new HashMap<>();
    CrashPoint crashPoint = CrashPoint.NONE;
    double voteTimeoutMs = 2000;
    final List<Double> latenciesMs = new ArrayList<>();

    Coordinator(String name, Sim sim) {
        this.name = name;
        this.sim = sim;
        sim.register(name);
    }

    void begin(String tx, Map<Participant, Participant.Op> ops, Consumer<Boolean> onDone) {
        Tx t = new Tx(new LinkedHashMap<>(ops), onDone, sim.now);
        txs.put(tx, t);
        participantsOf.put(tx, new ArrayList<>(ops.keySet()));
        ops.keySet().forEach(p -> directory.put(p.name, p));
        sim.log(name + " inicia " + tx + " com " + ops.keySet().stream().map(p -> p.name).toList());
        for (Map.Entry<Participant, Participant.Op> e : ops.entrySet()) {
            Participant p = e.getKey();
            Participant.Op op = e.getValue();
            sim.send(name, p.name, "PREPARE " + tx + " (" + op.key() + " " + Participant.signed(op.delta()) + ")", () -> p.prepare(tx, op, this));
        }
        sim.after(voteTimeoutMs, () -> {
            Tx cur = txs.get(tx);
            if (sim.isUp(name) && cur != null && cur.decision == null) {
                sim.log(name + ": timeout esperando votos de " + missingVotes(cur) + " → decide ABORT");
                decide(tx, false);
            }
        });
    }

    void vote(String tx, String from, boolean yes) {
        Tx t = txs.get(tx);
        if (t == null || t.decision != null) return;
        t.votes.put(from, yes);
        if (!yes) decide(tx, false);
        else if (t.votes.size() == t.ops.size()) decide(tx, true);
    }

    private void decide(String tx, boolean commit) {
        Tx t = txs.get(tx);
        t.decision = commit;
        if (commit && crashPoint == CrashPoint.BEFORE_DECISION) {
            crash();
            return;
        }
        String d = commit ? "COMMIT" : "ABORT";
        sim.fsync(name, d + " " + tx + (commit ? "   ← ponto de commit" : "   ← decisão"), () -> {
            List<String> rec = new ArrayList<>(List.of("DECISION", tx, d));
            participantsOf.get(tx).forEach(p -> rec.add(p.name));
            log.add(rec.toArray(String[]::new));
            if (commit && crashPoint == CrashPoint.AFTER_DECISION_PARTIAL) {
                Participant first = participantsOf.get(tx).get(0);
                sim.send(name, first.name, d + " " + tx, () -> first.decision(tx, true, this));
                sim.after(0.1, this::crash);
                return;
            }
            sendDecision(tx, commit);
        });
    }

    /** Manda a decisão a quem ainda não confirmou e agenda reenvio em 1 s. */
    private void sendDecision(String tx, boolean commit) {
        Tx t = txs.get(tx);
        if (!sim.isUp(name) || t == null) return;
        for (Participant p : participantsOf.get(tx)) {
            if (!t.acks.contains(p.name)) sim.send(name, p.name, (commit ? "COMMIT " : "ABORT ") + tx, () -> p.decision(tx, commit, this));
        }
        sim.after(1000, () -> {
            Tx cur = txs.get(tx);
            if (cur != null && cur.acks.size() < participantsOf.get(tx).size()) sendDecision(tx, commit);
        });
    }

    void ack(String tx, String from) {
        Tx t = txs.get(tx);
        if (t == null) return;
        t.acks.add(from);
        if (t.acks.size() == participantsOf.get(tx).size()) {
            txs.remove(tx);
            log.add(new String[]{"END", tx});
            latenciesMs.add(sim.now - t.startedAt);
            sim.log(name + ": todos confirmaram " + tx + " → END (pode esquecer a transação)");
            if (t.onDone != null) t.onDone.accept(t.decision);
        }
    }

    /** Um participante em dúvida pergunta a decisão. */
    void query(String tx, Participant asker) {
        String[] dec = decisionInLog(tx);
        if (dec != null) {
            sim.send(name, asker.name, dec[2] + " " + tx, () -> asker.decision(tx, dec[2].equals("COMMIT"), this));
            return;
        }
        Tx t = txs.get(tx);
        if (t != null && t.decision == null) {                      // ainda votando: decide abortar agora
            decide(tx, false);
            return;
        }
        if (t == null) {                                            // nenhum registro: presumed abort
            sim.send(name, asker.name, "ABORT " + tx + " (nenhum registro: presumed abort)", () -> asker.decision(tx, false, this));
        }
    }

    void crash() {
        sim.setUp(name, false);
        sim.log("✕ " + name + " CAI (perde tudo que estava em memória; o log fica)");
        txs.clear();
        participantsOf.clear();
    }

    void recover() {
        sim.setUp(name, true);
        List<String[]> unfinished = new ArrayList<>();
        Set<String> ended = new TreeSet<>();
        for (String[] r : log) if (r[0].equals("END")) ended.add(r[1]);
        for (String[] r : log) if (r[0].equals("DECISION") && !ended.contains(r[1])) unfinished.add(r);
        sim.log("↻ " + name + " volta e relê o log: " + (unfinished.isEmpty() ? "nenhuma decisão pendente" : "reenviar " + unfinished.stream().map(r -> r[2] + " " + r[1]).toList()));
        for (String[] r : unfinished) {
            List<Participant> ps = new ArrayList<>();
            for (int i = 3; i < r.length; i++) ps.add(directory.get(r[i]));
            participantsOf.put(r[1], ps);
            txs.put(r[1], new Tx(new LinkedHashMap<>(), null, sim.now));
            txs.get(r[1]).decision = r[2].equals("COMMIT");
            sendDecision(r[1], r[2].equals("COMMIT"));
        }
    }

    private String[] decisionInLog(String tx) {
        for (String[] r : log) if (r[0].equals("DECISION") && r[1].equals(tx)) return r;
        return null;
    }

    private List<String> missingVotes(Tx t) {
        return t.ops.keySet().stream().map(p -> p.name).filter(n -> !t.votes.containsKey(n)).toList();
    }
}
