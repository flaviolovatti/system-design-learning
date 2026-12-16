package systemdesign.partitioning.actors;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.LongConsumer;

/**
 * Um runtime de atores virtuais mínimo, de um thread só e com relógio simulado (µs).
 *
 * <p>Regras, como no Orleans:
 * <ul>
 *   <li>Ator virtual: existe sempre. A primeira mensagem ativa (carrega o estado) e a ociosidade desativa.</li>
 *   <li>Cada trecho de código de um ator roda sozinho (um "turno"): nunca há dois trechos do mesmo ator ao
 *       mesmo tempo, então o estado não precisa de lock.</li>
 *   <li>Não reentrante (padrão): o próximo pedido só começa quando o atual responder, mesmo que ele esteja
 *       esperando outra chamada. Reentrante: outro pedido pode começar enquanto o atual espera.</li>
 * </ul>
 */
final class Runtime {

    static final long TIMEOUT = Long.MIN_VALUE;
    static final long REJECTED = Long.MIN_VALUE + 1;

    /** O código de um ator. {@code msg} e {@code arg} são a mensagem; responda com {@code ctx.reply}. */
    interface Handler {
        void handle(Actor self, Ctx ctx, String msg, long arg);
    }

    final class Actor {
        final String id;
        final boolean reentrant;
        final Handler handler;
        long state;              // estado durável (o que é salvo e carregado)
        long stored;             // cópia "no banco"
        String status = "inativo";
        int inFlight;            // pedidos começados e ainda sem resposta
        long busyUntil;          // ocupado computando até este instante
        final ArrayDeque<Req> mailbox = new ArrayDeque<>();
        final ArrayDeque<Runnable> conts = new ArrayDeque<>();
        long lastUsed;
        int activations, deactivations, maxMailbox;
        boolean pumpScheduled;
        long pumpAt = -1;        // pump já agendado para este instante

        Actor(String id, boolean reentrant, Handler handler) {
            this.id = id;
            this.reentrant = reentrant;
            this.handler = handler;
        }
    }

    final class Req {
        final String msg;
        final long arg;
        final String from;
        final LongConsumer onReply;
        boolean answered;

        Req(String msg, long arg, String from, LongConsumer onReply) {
            this.msg = msg;
            this.arg = arg;
            this.from = from;
            this.onReply = onReply;
        }
    }

    /** O que um ator pode fazer durante um turno. */
    final class Ctx {
        final Actor self;
        final Req req;

        Ctx(Actor self, Req req) {
            this.self = self;
            this.req = req;
        }

        /** Chama outro ator; {@code then} roda neste ator (como continuação) com a resposta ou TIMEOUT. */
        void call(String target, String msg, long arg, LongConsumer then) {
            trace(self.id + " chama " + target + "." + msg);
            boolean[] done = {false};
            send(target, msg, arg, self.id, v -> {
                if (done[0]) return;
                done[0] = true;
                continueOn(self, () -> then.accept(v));
            });
            at(now + callTimeout, () -> {
                if (done[0]) return;
                done[0] = true;
                trace(self.id + ": chamada a " + target + "." + msg + " expirou");
                continueOn(self, () -> then.accept(TIMEOUT));
            });
        }

        /** Espera uma operação externa (banco, HTTP) sem ocupar o ator; {@code then} roda depois. */
        void await(long us, Runnable then) {
            at(now + us, () -> continueOn(self, then));
        }

        /** Computa: o ator fica ocupado e nada mais dele roda até terminar. */
        void work(long us, Runnable then) {
            self.busyUntil = now + us;
            at(now + us, () -> continueOn(self, then));
        }

        void reply(long value) {
            if (req.answered) return;
            req.answered = true;
            self.inFlight--;
            self.lastUsed = now;
            if (req.onReply != null) {
                LongConsumer r = req.onReply;
                at(now + net, () -> r.accept(value));
            }
            schedulePump(self);
            scheduleIdleCheck(self);
        }
    }

    private record Ev(long t, long seq, Runnable r) {
    }

    long now;
    private long seq;
    private final PriorityQueue<Ev> q = new PriorityQueue<>((a, b) -> a.t != b.t ? Long.compare(a.t, b.t) : Long.compare(a.seq, b.seq));
    final Map<String, Actor> actors = new LinkedHashMap<>();
    long net = 500;                 // atraso de rede por mensagem
    long activation = 5_000;        // carregar o estado ao ativar
    long idle = Long.MAX_VALUE;     // ociosidade até desativar
    long callTimeout = 30_000_000;  // tempo máximo de espera de uma chamada
    boolean tracing;
    final List<String> traceLog = new ArrayList<>();
    long messages;

    Actor define(String id, boolean reentrant, long initialState, Handler h) {
        Actor a = new Actor(id, reentrant, h);
        a.state = a.stored = initialState;
        actors.put(id, a);
        return a;
    }

    void at(long t, Runnable r) {
        q.add(new Ev(t, seq++, r));
    }

    void run() {
        while (!q.isEmpty()) {
            Ev e = q.poll();
            now = e.t;
            e.r.run();
        }
    }

    void trace(String s) {
        if (tracing) traceLog.add(String.format("%9s  %s", Fmt.ms(now), s));
    }

    /** Envia uma mensagem a um ator; ela chega depois do atraso de rede. */
    void send(String target, String msg, long arg, String from, LongConsumer onReply) {
        messages++;
        Req r = new Req(msg, arg, from, onReply);
        at(now + net, () -> deliver(actors.get(target), r));
    }

    private void deliver(Actor a, Req r) {
        a.mailbox.add(r);
        a.maxMailbox = Math.max(a.maxMailbox, a.mailbox.size());
        switch (a.status) {
            case "inativo" -> {
                a.status = "ativando";
                a.activations++;
                trace(a.id + ": ativando (carrega o estado)");
                at(now + activation, () -> {
                    a.state = a.stored;
                    a.status = "ativo";
                    a.lastUsed = now;
                    trace(a.id + ": ativo, estado = " + a.state);
                    pump(a);
                });
            }
            case "ativo" -> pump(a);
            default -> {
            }
        }
    }

    private void continueOn(Actor a, Runnable r) {
        a.conts.add(r);
        pump(a);
    }

    private void schedulePump(Actor a) {
        if (a.pumpScheduled) return;
        a.pumpScheduled = true;
        at(now, () -> {
            a.pumpScheduled = false;
            pump(a);
        });
    }

    private void pump(Actor a) {
        if (!a.status.equals("ativo")) return;
        while (true) {
            if (now < a.busyUntil) {
                schedulePumpAt(a, a.busyUntil);
                return;
            }
            if (!a.conts.isEmpty()) {
                a.conts.poll().run();
                continue;
            }
            if (!a.mailbox.isEmpty() && (a.reentrant || a.inFlight == 0)) {
                Req r = a.mailbox.poll();
                a.inFlight++;
                trace(a.id + ": começa " + r.msg + (r.from == null ? "" : " de " + r.from));
                a.handler.handle(a, new Ctx(a, r), r.msg, r.arg);
                continue;
            }
            return;
        }
    }

    private void schedulePumpAt(Actor a, long t) {
        if (a.pumpAt == t) return;
        a.pumpAt = t;
        at(t, () -> pump(a));
    }

    private void scheduleIdleCheck(Actor a) {
        if (idle == Long.MAX_VALUE) return;
        long stamp = a.lastUsed;
        at(now + idle, () -> {
            if (a.status.equals("ativo") && a.lastUsed == stamp && a.inFlight == 0 && a.mailbox.isEmpty() && a.conts.isEmpty()) {
                a.stored = a.state;
                a.status = "inativo";
                a.deactivations++;
                trace(a.id + ": desativado por ociosidade (estado " + a.state + " salvo)");
            }
        });
    }
}
