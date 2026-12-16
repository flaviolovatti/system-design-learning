package systemdesign.partitioning.snapshot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Banco simulado para estudar snapshots distribuídos: n nós com saldo, canais i → j e transferências
 * que levam tempo para chegar. O total de dinheiro é constante; um snapshot correto precisa somar
 * exatamente esse total, contando o que está nos saldos e o que está viajando nos canais.
 *
 * <p>Três formas de tirar a foto:
 * <ul>
 *   <li>{@link Algo#NAIVE}: cada nó grava o próprio saldo num instante do seu relógio, sem marcadores;</li>
 *   <li>{@link Algo#CHANDY_LAMPORT}: marcadores em canais FIFO; o nó grava o estado ao ver o primeiro
 *       marcador e grava cada canal de entrada até o marcador daquele canal chegar;</li>
 *   <li>{@link Algo#LAI_YANG}: sem exigir FIFO; cada mensagem leva a "cor" do remetente (branca = enviada
 *       antes de ele gravar) e os marcadores levam quantas brancas foram enviadas no canal.</li>
 * </ul>
 * Tudo é determinístico: relógio simulado em microssegundos e sorteios com semente fixa.
 */
final class Bank {

    enum Algo { NAIVE, CHANDY_LAMPORT, LAI_YANG }

    /** Transferência roteirizada (cenário passo a passo e simulador da página). */
    record Send(long atUs, int from, int to, int amount, long delayUs) { }

    /** Pedido de snapshot: no NAIVE, cada nó recebe um pedido com o seu instante local. */
    record Init(long atUs, int snap, int node) { }

    static final class Options {
        int n = 4;
        boolean ring = false;          // false = grafo completo; true = anel i → i + 1
        boolean fifo = true;
        long baseUs = 1000;            // atraso mínimo de uma mensagem
        double jitterMeanUs = 2000;    // + exponencial com esta média
        double sendMeanUs = 1000;      // intervalo médio entre transferências de cada nó
        int maxAmount = 50;
        long initial = 1000;
        long sendUntilUs = 100_000;
        long seed = 1;
        List<Send> script = null;      // se não for nulo, só estas transferências acontecem
        long markerDelayUs = 2000;     // atraso dos marcadores no modo roteirizado
        boolean trace = false;
    }

    /** Resultado de um snapshot depois que a simulação drena todos os canais. */
    record Result(int snap, long total, long expected, int orphans, int inTransit, int recordedMsgs,
                  long recordedMoney, boolean channelsExact, int markers, long startUs, long endUs,
                  long[] balances, boolean complete) {
        long error() { return total - expected; }
        double durationMs() { return (endUs - startUs) / 1000.0; }
    }

    // ------------------------------------------------------------------ estado
    static final class Msg {
        int id, from, to, amount, snap;
        boolean marker;
        long whiteCount;
        long sendT, recvT = -1;
        long sentMask, recvMask;
    }

    private static final class Rec {
        boolean recorded;
        long balance, at, doneAt = -1;
        boolean[] recording, closed;
        List<List<Msg>> chan = new ArrayList<>();
        long[] expect;
        int closedCount;
    }

    private record Ev(long t, long seq, int kind, Msg m, int node, int snap) { }

    private static final int SEND = 0, DELIVER = 1, INIT = 2;

    private final Options o;
    private final Algo algo;
    private final int n, snaps;
    private final long[] bal;
    private final Rec[][] rec;          // [snap][node]
    private final long[][][] whiteSent; // [snap][from][to]
    private final long[][][] whiteRecv; // [snap][to][from]
    private final long[][] last;        // FIFO: último instante de entrega em cada canal
    private final int[] markers;
    private final long[] startUs;
    private final List<Msg> transfers = new ArrayList<>();
    private final PriorityQueue<Ev> q = new PriorityQueue<>((a, b) -> a.t != b.t ? Long.compare(a.t, b.t) : Long.compare(a.seq, b.seq));
    private final Rng rng;
    private final List<String> trace = new ArrayList<>();
    private long seq, now;
    private int nextId;
    private int transfersSent, markersSent;

    Bank(Options o, Algo algo, List<Init> inits) {
        this.o = o;
        this.algo = algo;
        this.n = o.n;
        int s = 0;
        for (Init i : inits) s = Math.max(s, i.snap() + 1);
        this.snaps = s;
        bal = new long[n];
        java.util.Arrays.fill(bal, o.initial);
        rec = new Rec[snaps][n];
        for (int a = 0; a < snaps; a++) {
            for (int j = 0; j < n; j++) {
                Rec r = new Rec();
                r.recording = new boolean[n];
                r.closed = new boolean[n];
                r.expect = new long[n];
                java.util.Arrays.fill(r.expect, -1);
                for (int k = 0; k < n; k++) r.chan.add(new ArrayList<>());
                rec[a][j] = r;
            }
        }
        whiteSent = new long[snaps][n][n];
        whiteRecv = new long[snaps][n][n];
        last = new long[n][n];
        for (long[] row : last) java.util.Arrays.fill(row, Long.MIN_VALUE);
        markers = new int[snaps];
        startUs = new long[snaps];
        java.util.Arrays.fill(startUs, Long.MAX_VALUE);
        rng = new Rng(o.seed);
        for (Init i : inits) {
            push(i.atUs(), INIT, null, i.node(), i.snap());
            startUs[i.snap()] = Math.min(startUs[i.snap()], i.atUs());
        }
        if (o.script != null) {
            for (Send sd : o.script) {
                Msg m = new Msg();
                m.from = sd.from(); m.to = sd.to(); m.amount = sd.amount();
                m.whiteCount = sd.delayUs(); // guardado temporariamente: atraso roteirizado
                push(sd.atUs(), SEND, m, sd.from(), -1);
            }
        } else {
            for (int j = 0; j < n; j++) push(Math.round(rng.exp(o.sendMeanUs)), SEND, null, j, -1);
        }
    }

    static String name(int i) {
        return String.valueOf((char) ('A' + i));
    }

    private void push(long t, int kind, Msg m, int node, int snap) {
        q.add(new Ev(t, seq++, kind, m, node, snap));
    }

    private boolean isIncoming(int from, int to) {
        return from != to && (!o.ring || to == (from + 1) % n);
    }

    private int indegree() {
        return o.ring ? 1 : n - 1;
    }

    private long recordedMask(int j) {
        long mask = 0;
        for (int a = 0; a < snaps; a++) if (rec[a][j].recorded) mask |= 1L << a;
        return mask;
    }

    private void log(String s) {
        if (o.trace) trace.add(String.format(Locale.forLanguageTag("pt-BR"), "t = %6.3f ms  %s", now / 1000.0, s));
    }

    // ------------------------------------------------------------------ envio e entrega
    private void transmit(Msg m, long delayUs) {
        m.id = nextId++;
        m.sendT = now;
        long t = now + delayUs;
        if (o.fifo) {
            t = Math.max(t, last[m.from][m.to] + 1);
            last[m.from][m.to] = t;
        }
        push(t, DELIVER, m, m.to, m.snap);
    }

    private long delay() {
        return o.baseUs + Math.round(rng.exp(o.jitterMeanUs));
    }

    private void doSend(Ev e) {
        int i = e.node();
        Msg m;
        long d;
        if (o.script != null) {
            m = e.m();
            d = m.whiteCount;
            m.whiteCount = 0;
            if (bal[i] < m.amount) return;
        } else {
            if (now > o.sendUntilUs) return;
            push(now + Math.max(1, Math.round(rng.exp(o.sendMeanUs))), SEND, null, i, -1);
            if (bal[i] < 1) return;
            m = new Msg();
            m.from = i;
            m.to = o.ring ? (i + 1) % n : pickOther(i);
            m.amount = 1 + rng.nextInt((int) Math.min(o.maxAmount, bal[i]));
            d = delay();
        }
        bal[i] -= m.amount;
        m.sentMask = recordedMask(i);
        for (int a = 0; a < snaps; a++) if (!rec[a][i].recorded) whiteSent[a][i][m.to]++;
        transfersSent++;
        transfers.add(m);
        transmit(m, d);
        log(name(i) + " envia " + m.amount + " a " + name(m.to) + " (saldo " + bal[i] + ")");
    }

    private int pickOther(int i) {
        int k = rng.nextInt(n - 1);
        return k >= i ? k + 1 : k;
    }

    private void record(int j, int s, String why) {
        Rec r = rec[s][j];
        r.recorded = true;
        r.balance = bal[j];
        r.at = now;
        StringBuilder out = new StringBuilder();
        if (algo == Algo.NAIVE) {
            r.doneAt = now;
            log(name(j) + " grava saldo " + bal[j] + " (relógio local)");
            return;
        }
        for (int i = 0; i < n; i++) if (isIncoming(i, j)) r.recording[i] = true;
        for (int k = 0; k < n; k++) {
            if (!isIncoming(j, k)) continue;
            Msg mk = new Msg();
            mk.from = j; mk.to = k; mk.marker = true; mk.snap = s;
            mk.whiteCount = whiteSent[s][j][k];
            mk.sentMask = recordedMask(j);
            markers[s]++;
            markersSent++;
            transmit(mk, o.script != null ? o.markerDelayUs : delay());
            out.append(out.length() == 0 ? "" : ", ").append(name(k));
            if (algo == Algo.LAI_YANG) out.append(" [brancas: ").append(mk.whiteCount).append("]");
        }
        log(name(j) + " grava saldo " + bal[j] + why + "; marcador para " + out);
    }

    private void close(int j, int s, int i) {
        Rec r = rec[s][j];
        if (r.closed[i]) return;
        r.closed[i] = true;
        r.recording[i] = false;
        r.closedCount++;
        List<Msg> c = r.chan.get(i);
        long sum = 0;
        for (Msg m : c) sum += m.amount;
        log(name(j) + " fecha canal " + name(i) + "→" + name(j) + ": " + (c.isEmpty() ? "vazio" : c.size() + " msg, " + sum));
        if (r.closedCount == indegree()) r.doneAt = now;
    }

    private void checkComplete(int j, int s, int i) {
        Rec r = rec[s][j];
        if (!r.closed[i] && r.expect[i] >= 0 && whiteRecv[s][j][i] == r.expect[i]) close(j, s, i);
    }

    private void deliver(Ev e) {
        Msg m = e.m();
        int j = m.to, i = m.from;
        m.recvT = now;
        if (m.marker) {
            int s = m.snap;
            Rec r = rec[s][j];
            log(name(j) + " recebe marcador de " + name(i));
            if (algo == Algo.CHANDY_LAMPORT) {
                if (!r.recorded) record(j, s, " (1º marcador, de " + name(i) + ")");
                close(j, s, i);
            } else {
                if (!r.recorded) record(j, s, " (1º marcador, de " + name(i) + ")");
                r.expect[i] = m.whiteCount;
                checkComplete(j, s, i);
            }
            return;
        }
        if (algo == Algo.LAI_YANG) {
            for (int s = 0; s < snaps; s++) {
                if ((m.sentMask >>> s & 1) == 1 && !rec[s][j].recorded) record(j, s, " (mensagem vermelha de " + name(i) + " antes de aplicar)");
            }
        }
        m.recvMask = recordedMask(j);
        for (int s = 0; s < snaps; s++) {
            Rec r = rec[s][j];
            if (algo == Algo.CHANDY_LAMPORT && r.recorded && r.recording[i]) r.chan.get(i).add(m);
            if (algo == Algo.LAI_YANG && (m.sentMask >>> s & 1) == 0) {
                whiteRecv[s][j][i]++;
                if (r.recorded) r.chan.get(i).add(m);
            }
        }
        bal[j] += m.amount;
        boolean inChan = false;
        for (int s = 0; s < snaps; s++) inChan |= rec[s][j].chan.get(i).contains(m);
        log(name(j) + " recebe " + m.amount + " de " + name(i) + " (saldo " + bal[j] + ")" + (inChan ? " → gravada no canal" : ""));
        if (algo == Algo.LAI_YANG) for (int s = 0; s < snaps; s++) if (rec[s][j].recorded) checkComplete(j, s, i);
    }

    // ------------------------------------------------------------------ execução e verificação
    List<Result> run() {
        while (!q.isEmpty()) {
            Ev e = q.poll();
            now = e.t();
            switch (e.kind()) {
                case SEND -> doSend(e);
                case DELIVER -> deliver(e);
                case INIT -> {
                    if (!rec[e.snap()][e.node()].recorded) record(e.node(), e.snap(), algo == Algo.NAIVE ? "" : " (iniciador)");
                }
                default -> throw new IllegalStateException();
            }
        }
        List<Result> out = new ArrayList<>();
        long expected = n * o.initial;
        for (int s = 0; s < snaps; s++) out.add(check(s, expected));
        return out;
    }

    private Result check(int s, long expected) {
        long total = 0, recMoney = 0, end = Long.MIN_VALUE;
        int recMsgs = 0;
        boolean complete = true;
        long[] balances = new long[n];
        Set<Integer> inChannels = new HashSet<>();
        for (int j = 0; j < n; j++) {
            Rec r = rec[s][j];
            complete &= r.recorded && r.doneAt >= 0;
            balances[j] = r.balance;
            total += r.balance;
            end = Math.max(end, r.doneAt);
            for (List<Msg> c : r.chan) {
                for (Msg m : c) {
                    recMoney += m.amount;
                    recMsgs++;
                    inChannels.add(m.id);
                }
            }
        }
        total += recMoney;
        int orphans = 0, inTransit = 0;
        Set<Integer> transit = new HashSet<>();
        for (Msg m : transfers) {
            boolean sent = (m.sentMask >>> s & 1) == 1, recv = (m.recvMask >>> s & 1) == 1;
            if (sent == recv) continue;                     // antes do corte dos dois lados, ou depois dos dois
            if (!sent) { inTransit++; transit.add(m.id); }  // enviada antes do corte do remetente, recebida depois do corte do destino
            else orphans++;                                  // enviada depois do corte, recebida antes: órfã
        }
        return new Result(s, total, expected, orphans, inTransit, recMsgs, recMoney, transit.equals(inChannels),
                markers[s], startUs[s], end, balances, complete);
    }

    List<String> trace() {
        return trace;
    }

    int transfersSent() {
        return transfersSent;
    }

    int markersSent() {
        return markersSent;
    }

    long[] balances() {
        return bal.clone();
    }
}
