package systemdesign.storage.backup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Um banco simulado: uma tabela de pedidos que recebe 1 escrita por segundo durante dias.
 *
 * Tudo o que acontece com a tabela fica no log (o WAL dos exemplos 18, 27 e 38). O estado em
 * qualquer instante é o resultado de reaplicar o log até ali, e é exatamente isso que um
 * backup com recuperação até um instante (PITR) faz: parte de uma cópia antiga e reaplica o log.
 *
 * O log guarda as escritas legítimas e, quando injetadas, as erradas (um DELETE sem WHERE, um bug
 * que corrompe valores). A "verdade" contra a qual medimos uma restauração é o estado que existiria
 * com as escritas legítimas.
 */
final class History {

    static final long DAY = 86_400, HOUR = 3_600;

    /** Uma entrada do log. {@code bad} marca a escrita errada (o DELETE do bug, o ransomware). */
    record Rec(long lsn, long t, Op op, int id, String value, boolean bad) {
    }

    enum Op { PUT, DELETE, DELETE_ALL }

    final List<Rec> wal = new ArrayList<>();
    private final Random rnd;
    private long lsn;
    private int nextId;

    History(long seed) {
        this.rnd = new Random(seed);
    }

    /** 20 mil pedidos iniciais e depois 1 escrita por segundo até {@code untilT}. */
    static History generate(long untilT, long seed) {
        History h = new History(seed);
        for (int i = 0; i < 20_000; i++) h.append(0, Op.PUT, h.nextId++, "pedido-" + i + "@0", false);
        for (long t = 1; t <= untilT; t++) h.writeAt(t);
        return h;
    }

    /** Uma escrita legítima: 80% atualiza um pedido, 15% cria, 5% apaga. */
    void writeAt(long t) {
        int r = rnd.nextInt(100);
        if (r < 80) append(t, Op.PUT, rnd.nextInt(nextId), "status@" + t, false);
        else if (r < 95) append(t, Op.PUT, nextId++, "novo@" + t, false);
        else append(t, Op.DELETE, rnd.nextInt(nextId), null, false);
    }

    Rec append(long t, Op op, int id, String value, boolean bad) {
        Rec rec = new Rec(++lsn, t, op, id, value, bad);
        wal.add(rec);
        return rec;
    }

    /** Insere uma escrita errada no instante {@code t}, mantendo o log em ordem de tempo. */
    static History withBadOp(History base, long t, Op op) {
        History h = new History(0);
        for (Rec r : base.wal) {
            if (r.t() > t && !h.injected) {
                h.append(t, op, -1, null, true);
                h.injected = true;
            }
            h.append(r.t(), r.op(), r.id(), r.value(), false);
        }
        return h;
    }

    private boolean injected;

    // ---------- reaplicar ----------

    static void apply(Map<Integer, String> state, Rec r) {
        switch (r.op()) {
            case PUT -> state.put(r.id(), r.value());
            case DELETE -> state.remove(r.id());
            case DELETE_ALL -> state.clear();
        }
    }

    /** Estado depois de reaplicar o log até o instante {@code t} (inclusive). */
    Map<Integer, String> stateAt(long t) {
        Map<Integer, String> s = new HashMap<>();
        for (Rec r : wal) {
            if (r.t() > t) break;
            apply(s, r);
        }
        return s;
    }

    /** O que existiria em {@code t} se só as escritas legítimas tivessem acontecido. */
    Map<Integer, String> truthAt(long t) {
        Map<Integer, String> s = new HashMap<>();
        for (Rec r : wal) {
            if (r.t() > t) break;
            if (!r.bad()) apply(s, r);
        }
        return s;
    }

    /** Escritas legítimas no intervalo (from, to]: o que uma restauração até {@code from} perde. */
    long legitWritesIn(long from, long to) {
        long n = 0;
        for (Rec r : wal) if (!r.bad() && r.t() > from && r.t() <= to) n++;
        return n;
    }

    /** Linhas diferentes entre dois estados (faltando, sobrando ou com outro valor). */
    static int diff(Map<Integer, String> a, Map<Integer, String> b) {
        int d = 0;
        for (Map.Entry<Integer, String> e : a.entrySet()) if (!e.getValue().equals(b.get(e.getKey()))) d++;
        for (Integer k : b.keySet()) if (!a.containsKey(k)) d++;
        return d;
    }

    static String clock(long t) {
        long d = t / DAY, h = (t % DAY) / HOUR, m = (t % HOUR) / 60, s = t % 60;
        return String.format("dia %d %02d:%02d:%02d", d, h, m, s);
    }
}
