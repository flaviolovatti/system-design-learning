package systemdesign.partitioning.distlock;

import java.util.PriorityQueue;
import java.util.Random;

/**
 * 5 clientes incrementando o MESMO contador (ler → somar 1 → gravar), por 2 minutos simulados.
 *
 * Entre a leitura e a escrita, cada cliente "trabalha" por um tempo: quase sempre ~25 ms, mas
 * em 3% das vezes sofre uma pausa longa (GC stop-the-world, swap, VM migrada) de ~1,5 s em média,
 * maior que o lease de 1 s. É nessas pausas que dois clientes acham que têm o lock ao mesmo tempo.
 *
 * Medimos ATUALIZAÇÕES PERDIDAS: escritas que o cliente achou que deram certo, mas cujo efeito
 * foi sobrescrito. Perdidas = escritas aceitas − valor final do contador.
 */
final class CounterSimulation {

    enum Mode { NO_LOCK, LOCK, LOCK_FENCED_WRITES, LOCK_FENCED_READ_WRITE }

    record Result(Mode mode, long acceptedWrites, long finalValue, long rejected, long longPauses) {
        long lost() { return acceptedWrites - finalValue; }
    }

    private record Ev(long t, long seq, Runnable r) implements Comparable<Ev> {
        public int compareTo(Ev o) { return t != o.t ? Long.compare(t, o.t) : Long.compare(seq, o.seq); }
    }

    static final int CLIENTS = 5;
    static final long TTL = 1000, DURATION = 120_000;

    private final PriorityQueue<Ev> q = new PriorityQueue<>();
    private long now, seq, longPauses;
    private final Random rng;
    private final Mode mode;
    private final LockService locks;
    private final FencedStorage storage;

    private CounterSimulation(Mode mode, long seed) {
        this.mode = mode;
        this.rng = new Random(seed);
        this.locks = new LockService(() -> now, true, s -> {});
        this.storage = new FencedStorage(switch (mode) {
            case NO_LOCK, LOCK -> FencedStorage.Fencing.NONE;
            case LOCK_FENCED_WRITES -> FencedStorage.Fencing.WRITES;
            case LOCK_FENCED_READ_WRITE -> FencedStorage.Fencing.READ_WRITE;
        });
    }

    static Result run(Mode mode, long seed) {
        CounterSimulation s = new CounterSimulation(mode, seed);
        for (int c = 0; c < CLIENTS; c++) {
            String id = "c" + c;
            s.at(s.rng.nextInt(50), () -> s.cycle(id));
        }
        while (!s.q.isEmpty() && s.q.peek().t <= DURATION) {
            Ev e = s.q.poll();
            s.now = e.t;
            e.r.run();
        }
        return new Result(mode, s.storage.accepted, s.storage.get("contador"), s.storage.rejected, s.longPauses);
    }

    /** Um ciclo do cliente: (adquire) → lê → trabalha → grava → (libera) → repete. */
    private void cycle(String id) {
        if (mode == Mode.NO_LOCK) {
            int v = storage.read("contador", 0);
            at(work(), () -> {
                storage.write("contador", v + 1, 0);
                at(think(), () -> cycle(id));
            });
            return;
        }
        var lease = locks.tryAcquire("contador", id, TTL);
        if (lease.isEmpty()) {                                    // ocupado: tenta de novo em breve
            at(20, () -> cycle(id));
            return;
        }
        long token = lease.get().token();
        int v;
        try {
            v = storage.read("contador", token);
        } catch (FencedStorage.StaleTokenException e) {
            locks.release(lease.get());
            at(think(), () -> cycle(id));
            return;
        }
        at(work(), () -> {
            try {
                storage.write("contador", v + 1, token);          // o cliente ACHA que ainda tem o lock
            } catch (FencedStorage.StaleTokenException e) {
                // recusado: o cliente descobre que perdeu o lock e tentará de novo (sem estragar nada)
            }
            locks.release(lease.get());
            at(think(), () -> cycle(id));
        });
    }

    private long work() {
        if (rng.nextDouble() < 0.03) {                            // pausa longa: GC, swap, VM pausada
            longPauses++;
            return Math.round(-1500 * Math.log(1 - rng.nextDouble()));
        }
        return 5 + Math.round(-20 * Math.log(1 - rng.nextDouble()));
    }

    private long think() {
        return Math.round(-10 * Math.log(1 - rng.nextDouble()));
    }

    private void at(long delay, Runnable r) {
        q.add(new Ev(now + delay, seq++, r));
    }
}
