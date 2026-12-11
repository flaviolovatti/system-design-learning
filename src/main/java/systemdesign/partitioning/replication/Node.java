package systemdesign.partitioning.replication;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.function.LongConsumer;

/**
 * Um nó do banco: pode ser o LÍDER (aceita escritas) ou um SEGUIDOR (aplica o log do líder e serve leituras).
 *
 * Líder: cada escrita vira uma entrada no log com um número de sequência crescente, o LSN (log sequence number,
 * como o LSN do WAL no Postgres ou a posição do binlog no MySQL). O líder aplica, grava no disco (fsync) e manda a
 * entrada para cada seguidor. Quando confirma ao cliente depende do modo:
 *  - ASSÍNCRONO: logo depois do fsync local. Rápido; se o líder morrer, o que ainda não chegou a nenhum seguidor some.
 *  - SEMI-SÍNCRONO: quando pelo menos UM seguidor confirmou. Cada escrita confirmada está em dois lugares.
 *  - SÍNCRONO: quando TODOS confirmaram. O seguidor mais lento (ou fora do ar) dita a latência de toda escrita.
 *
 * Seguidor: recebe as entradas em ordem e aplica uma por vez (uma fila). Se ele aplica mais devagar do que o líder
 * escreve, ou se para um pouco (uma consulta pesada, um vacuum, um pico de disco), a fila cresce: é o ATRASO DE RÉPLICA.
 *
 * Época (epoch, term, generation): cada promoção a líder incrementa o número. Um seguidor recusa entradas de uma época
 * mais antiga que a sua: é o que impede um líder antigo, que voltou achando que ainda manda, de ser obedecido (fencing).
 */
final class Node {

    enum Mode { ASYNC, SEMI_SYNC, SYNC }

    record Entry(long lsn, String key, String value, long epoch) {
    }

    /** Valor lido e a versão (LSN da escrita que o produziu). */
    record Versioned(String value, long lsn) {
    }

    final String name;
    private final Sim sim;
    /** Latência de ida (e de volta) entre este nó e o líder. */
    double oneWayMs;
    /** Tempo para aplicar uma entrada (o seguidor é uma fila com um servidor). */
    DoubleSupplier serviceMs = () -> 0.05;
    double fsyncMs = 1.0;
    boolean up = true;
    boolean leader;
    long epoch = 1;
    Mode mode = Mode.ASYNC;

    // estado replicado
    final Map<String, Versioned> data = new HashMap<>();
    final List<Entry> log = new ArrayList<>();
    long appliedLsn;
    long receivedLsn;
    final Map<Long, Double> appliedAt = new HashMap<>();

    // fila de aplicação (seguidor)
    private final ArrayDeque<Entry> pending = new ArrayDeque<>();
    private boolean busy;
    double stalledUntil = -1;
    long rejected;
    /** Recusa entradas de épocas antigas. Desligado só para a demo mostrar o split brain. */
    boolean fencing = true;

    // estado do líder
    List<Node> followers = new ArrayList<>();
    private long lastLsn;
    private final Map<Long, Integer> acks = new HashMap<>();
    private final Map<Long, LongConsumer> waiting = new HashMap<>();
    final List<Long> ackedToClient = new ArrayList<>();

    Node(String name, Sim sim, double oneWayMs) {
        this.name = name;
        this.sim = sim;
        this.oneWayMs = oneWayMs;
    }

    // ---------- líder ----------

    /** Escreve; chama {@code onAck} com o LSN quando a escrita é confirmada ao cliente (ou −1 se o nó não é líder). */
    long write(String key, String value, LongConsumer onAck) {
        if (!up || !leader) {
            if (onAck != null) onAck.accept(-1);
            return -1;
        }
        long lsn = ++lastLsn;
        Entry e = new Entry(lsn, key, value, epoch);
        applyLocal(e);
        receivedLsn = lsn;
        sim.after(fsyncMs, () -> {
            if (!up) return;                                       // morreu antes do fsync: nem confirmou
            for (Node f : followers) {                             // commit local feito: manda o log aos seguidores
                sim.after(f.oneWayMs, () -> { if (up) f.receive(e, this); });   // líder morto: o que estava a caminho se perde
            }
            if (mode == Mode.ASYNC || followers.isEmpty()) confirm(lsn, onAck);
            else {
                waiting.put(lsn, onAck);
                tryConfirm(lsn);
            }
        });
        return lsn;
    }

    private void confirm(long lsn, LongConsumer onAck) {
        ackedToClient.add(lsn);
        if (onAck != null) onAck.accept(lsn);
    }

    /** Um seguidor confirmou que aplicou {@code lsn}. */
    void followerAck(long lsn) {
        if (!up) return;
        acks.merge(lsn, 1, Integer::sum);
        tryConfirm(lsn);
    }

    private void tryConfirm(long lsn) {
        LongConsumer cb = waiting.get(lsn);
        if (cb == null && !waiting.containsKey(lsn)) return;
        int got = acks.getOrDefault(lsn, 0);
        int need = mode == Mode.SEMI_SYNC ? 1 : followers.size();
        if (got >= need) {
            waiting.remove(lsn);
            confirm(lsn, cb);
        }
    }

    long lastLsn() {
        return lastLsn;
    }

    /** Escritas ainda esperando confirmação dos seguidores (o cliente está parado esperando). */
    int waitingForAcks() {
        return waiting.size();
    }

    // ---------- seguidor ----------

    void receive(Entry e, Node from) {
        if (!up) return;
        if (fencing && e.epoch() < epoch) {                       // fencing: líder de uma época antiga
            rejected++;
            return;
        }
        receivedLsn = Math.max(receivedLsn, e.lsn());
        pending.add(e);
        pump(from);
    }

    private void pump(Node from) {
        if (busy || pending.isEmpty() || !up) return;
        busy = true;
        double start = Math.max(sim.now, stalledUntil);
        double done = start + serviceMs.getAsDouble();
        sim.at(done, () -> {
            busy = false;
            if (!up) return;
            Entry e = pending.poll();
            applyLocal(e);
            if (from.up) {
                long lsn = e.lsn();
                sim.after(oneWayMs, () -> from.followerAck(lsn));
            }
            pump(from);
        });
    }

    /** Para de aplicar por um tempo (consulta pesada, vacuum, disco saturado). Continua recebendo e enfileirando. */
    void stall(double atMs, double durationMs) {
        sim.at(atMs, () -> stalledUntil = atMs + durationMs);
    }

    private void applyLocal(Entry e) {
        data.put(e.key(), new Versioned(e.value(), e.lsn()));
        log.add(e);
        appliedLsn = e.lsn();
        appliedAt.put(e.lsn(), sim.now);
    }

    // ---------- leitura e failover ----------

    Versioned read(String key) {
        return data.getOrDefault(key, new Versioned(null, 0));
    }

    /** Promove este seguidor: aplica o que já recebeu, assume uma época nova e passa a aceitar escritas. */
    void promote(List<Node> newFollowers) {
        while (!pending.isEmpty()) applyLocal(pending.poll());
        busy = false;
        leader = true;
        epoch++;
        lastLsn = appliedLsn;
        followers = new ArrayList<>(newFollowers);
        for (Node f : newFollowers) f.epoch = epoch;
    }

    int queueLength() {
        return pending.size();
    }
}
