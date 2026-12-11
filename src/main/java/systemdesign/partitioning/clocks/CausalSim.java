package systemdesign.partitioning.clocks;

import systemdesign.partitioning.clocks.Clocks.HlcTs;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/**
 * N nós trocando mensagens, com os quatro relógios rodando lado a lado em cada evento.
 *
 * Cada nó, a cada 1–5 ms (tempo real), faz um evento local ou manda uma mensagem a um nó sorteado.
 * A mensagem chega 1–10 ms depois. Tudo é determinístico para uma semente, e cada evento guarda o
 * tempo real (que nenhum nó conhece) para a demo medir quem acertou a ordem.
 */
final class CausalSim {

    enum Kind { LOCAL, SEND, RECV }

    /** Um evento com todos os carimbos. {@code cause} é o envio correspondente, para um RECV. */
    record Event(int node, Kind kind, double trueMs, long phys, long lamport, long[] vector, HlcTs hlc, Event cause) {
    }

    private record Pending(double at, long seq, Runnable action) {
    }

    final List<Event> events = new ArrayList<>();
    final Clocks.Physical[] physical;
    final Clocks.Hlc[] hlc;
    private final Clocks.Lamport[] lamport;
    private final Clocks.Vector[] vector;
    private final PriorityQueue<Pending> queue = new PriorityQueue<>((a, b) -> a.at != b.at ? Double.compare(a.at, b.at) : Long.compare(a.seq, b.seq));
    private final Random rng;
    private final int n;
    private long seq;
    double minLatencyMs = 1, maxLatencyMs = 10;
    double minGapMs = 1, maxGapMs = 5;

    CausalSim(Clocks.Physical[] physical, long seed) {
        this.n = physical.length;
        this.physical = physical;
        this.rng = new Random(seed);
        this.hlc = new Clocks.Hlc[n];
        this.lamport = new Clocks.Lamport[n];
        this.vector = new Clocks.Vector[n];
        for (int i = 0; i < n; i++) {
            hlc[i] = new Clocks.Hlc();
            lamport[i] = new Clocks.Lamport();
            vector[i] = new Clocks.Vector(n, i);
        }
    }

    void run(double durationMs) {
        for (int i = 0; i < n; i++) {
            int node = i;
            at(rng.nextDouble() * 5, () -> act(node, durationMs));
        }
        while (!queue.isEmpty()) {
            Pending p = queue.poll();
            p.action.run();
        }
    }

    private void act(int node, double end) {
        double t = currentTime;
        if (t > end) return;
        if (rng.nextBoolean()) {
            local(node, t, Kind.LOCAL);
        } else {
            Event send = local(node, t, Kind.SEND);
            int to = rng.nextInt(n - 1);
            if (to >= node) to++;
            int dest = to;
            double lat = minLatencyMs + rng.nextDouble() * (maxLatencyMs - minLatencyMs);
            at(t + lat, () -> receive(dest, send));
        }
        at(t + minGapMs + rng.nextDouble() * (maxGapMs - minGapMs), () -> act(node, end));
    }

    private Event local(int node, double t, Kind kind) {
        long pt = physical[node].read(t);
        Event e = new Event(node, kind, t, pt, lamport[node].tick(), vector[node].tick(), hlc[node].now(pt), null);
        events.add(e);
        return e;
    }

    private void receive(int node, Event send) {
        double t = currentTime;
        long pt = physical[node].read(t);
        Event e = new Event(node, Kind.RECV, t, pt, lamport[node].receive(send.lamport()), vector[node].receive(send.vector()),
                hlc[node].receive(send.hlc(), pt), send);
        events.add(e);
    }

    private double currentTime;

    private void at(double t, Runnable r) {
        queue.add(new Pending(t, seq++, () -> {
            currentTime = t;
            r.run();
        }));
    }

    Random rng() {
        return rng;
    }
}
