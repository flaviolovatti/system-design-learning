package systemdesign.messaging.durableexecution;

import static systemdesign.common.Console.title;
import static systemdesign.messaging.durableexecution.Fmt.D;
import static systemdesign.messaging.durableexecution.Fmt.H;
import static systemdesign.messaging.durableexecution.Fmt.MIN;
import static systemdesign.messaging.durableexecution.Fmt.S;

import systemdesign.messaging.durableexecution.WorkflowContext.ActivityFailure;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Demo de execução durável (estilo Temporal) em 8 cenários: histórico de eventos, queda do worker e replay,
 * atividades at-least-once e idempotência, retry e compensação, timeouts e heartbeat, determinismo e
 * versionamento, continue-as-new e sinais com query. Tudo em memória, num thread só, com relógio simulado
 * e sem aleatoriedade real. Acompanhe com docs/messaging/82-durable-execution.html.
 */
public class DurableExecutionDemo {

    static final ActivityOptions OPT = ActivityOptions.of(10 * S);

    /** O pedido: três atividades, 30 dias de prazo de devolução e o repasse ao vendedor. */
    static final Workflow PEDIDO = (ctx, in) -> {
        ctx.setStatus("reservando estoque");
        ctx.activity("reservarEstoque", in, OPT);
        ctx.setStatus("cobrando");
        String pg = ctx.activity("cobrar", in, OPT);
        ctx.setStatus("emitindo nota");
        String nf = ctx.activity("emitirNota", pg, OPT);
        ctx.setStatus("prazo de devolução (30 d)");
        ctx.sleep("prazoDevolucao", 30 * D);
        ctx.setStatus("repassando ao vendedor");
        ctx.activity("repassarVendedor", pg, OPT);
        return nf;
    };

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_history();
        scenario2_crash();
        scenario3_atLeastOnce();
        scenario4_retry();
        scenario5_timeouts();
        scenario6_determinism();
        scenario7_continueAsNew();
        scenario8_signals();
    }

    static String n(long v) {
        return String.format("%,d", v);
    }

    /** As quatro atividades do pedido, com duração fixa e contador por nome. */
    static Engine pedidoEngine() {
        Engine e = new Engine();
        e.deploy("Pedido", PEDIDO);
        e.activity("reservarEstoque", c -> { c.work(200); return "reserva-" + c.input(); });
        e.activity("cobrar", c -> { c.work(300); return "pg-" + c.input(); });
        e.activity("emitirNota", c -> { c.work(150); return "nf-" + c.input(); });
        e.activity("repassarVendedor", c -> { c.work(250); return "repasse-" + c.input(); });
        return e;
    }

    static void printHistory(History h) {
        for (Event ev : h.events()) {
            String what = ev.name().isEmpty() ? "" : ev.name();
            String data = ev.data().isEmpty() ? "" : " → " + ev.data();
            if (ev.kind() == Event.Kind.TIMER_STARTED) data = " → dispara em " + Fmt.t(Long.parseLong(ev.data()));
            System.out.printf("  %2d  %-15s %-19s %-17s%s%n", ev.seq(), Fmt.t(ev.time()), ev.kind(), what, data);
        }
    }

    /** O histórico de um pedido inteiro e o estado do servidor no meio do prazo de 30 dias. */
    static void scenario1_history() {
        title("Cenário 1 — O histórico de um pedido, evento por evento");
        Engine e = pedidoEngine();
        e.start("pedido-1001", "Pedido", "1001");
        e.runUntil(15 * D);
        System.out.printf("  Em %s: status (query) = \"%s\"; tarefas de workflow na fila: 0; de atividade: 0; timers pendentes: 1.%n",
                Fmt.t(e.now()), e.query("pedido-1001"));
        System.out.println("  Nenhuma thread está parada esperando os 30 dias: o prazo é uma linha no servidor.");
        e.runUntilIdle();
        System.out.println();
        printHistory(e.run("pedido-1001").history());
        System.out.printf("%n  %d eventos, %d tarefas de workflow, %d execuções de atividade.%n",
                e.run("pedido-1001").history().size(), e.workflowTaskCount, e.executions.values().stream().mapToInt(i -> i).sum());
        System.out.printf("  Replay: cada tarefa reexecutou o código desde o início; somando as %d tarefas, %d comandos vieram do histórico (0+1+2+3+4+5).%n",
                e.workflowTaskCount, e.replayedCommands);
    }

    /** O worker cai depois da cobrança: o próximo retoma pelo histórico; um código comum recomeça do zero. */
    static void scenario2_crash() {
        title("Cenário 2 — O worker cai depois de cobrar");
        Engine e = pedidoEngine();
        e.start("pedido-1002", "Pedido", "1002");
        e.runSteps(4);
        History h = e.run("pedido-1002").history();
        System.out.printf("  Worker A processou 4 tarefas (reservar e cobrar concluídas, %d eventos) e o processo morreu.%n", h.size());
        int replayBefore = e.replayedCommands;
        e.runSteps(1);
        System.out.printf("  Worker B pegou a tarefa seguinte: reexecutou o código, %d comandos vieram do histórico, agendou emitirNota.%n",
                e.replayedCommands - replayBefore);
        e.runUntilIdle();
        System.out.println("  Execuções por atividade, com execução durável: " + e.executions + " → status " + e.run("pedido-1002").status());

        Map<String, Integer> naive = new LinkedHashMap<>();
        List<String> steps = List.of("reservarEstoque", "cobrar", "emitirNota", "repassarVendedor");
        for (int attempt = 1; attempt <= 2; attempt++) {
            for (String s : steps) {
                if (attempt == 1 && s.equals("emitirNota")) break;   // o processo morre aqui
                naive.merge(s, 1, Integer::sum);
            }
        }
        System.out.println("  Execuções por atividade, método comum reiniciado do começo: " + naive);
        System.out.println("  O método comum guarda o progresso em variáveis locais: ao reiniciar, reserva e cobra de novo.");
    }

    /** Gateway de pagamento de mentira, com ou sem deduplicação por chave de idempotência. */
    static final class Gateway {
        final boolean dedup;
        final Map<String, String> byKey = new HashMap<>();
        int charges;

        Gateway(boolean dedup) {
            this.dedup = dedup;
        }

        String charge(String key) {
            if (dedup && byKey.containsKey(key)) return byKey.get(key);
            charges++;
            String id = "cobranca-" + charges;
            if (dedup) byKey.put(key, id);
            return id;
        }
    }

    /** O worker morre depois de o gateway aceitar a cobrança e antes de avisar o servidor. */
    static void scenario3_atLeastOnce() {
        title("Cenário 3 — Atividade at-least-once: o worker morre entre cobrar e avisar");
        for (boolean dedup : new boolean[]{false, true}) {
            Gateway gw = new Gateway(dedup);
            Engine e = pedidoEngine();
            e.activity("cobrar", c -> {
                c.work(300);
                String id = gw.charge(c.idempotencyKey());
                if (c.attempt() == 1) throw new Activity.WorkerCrash();
                return id;
            });
            e.start("pedido-1003", "Pedido", "1003");
            e.runUntilIdle();
            System.out.printf("  %s:%n", dedup ? "gateway deduplica pela chave " + "pedido-1003/1" : "gateway sem chave de idempotência");
            for (String l : e.attemptsLog) if (l.startsWith("cobrar")) System.out.println("    " + l);
            String result = e.run("pedido-1003").history().events().stream()
                    .filter(ev -> ev.kind() == Event.Kind.ACTIVITY_COMPLETED && ev.name().equals("cobrar")).findFirst().orElseThrow().data();
            System.out.printf("    histórico: 1 ACTIVITY_COMPLETED (%s); cobranças no gateway: %d%n", result, gw.charges);
        }
        System.out.println("  O histórico registra um resultado só, mas o efeito no mundo aconteceu duas vezes sem a chave.");
        System.out.println("  Durable execution garante o workflow exactly-once; a atividade continua at-least-once.");
    }

    static final Workflow PEDIDO_COMPENSA = (ctx, in) -> {
        ctx.activity("reservarEstoque", in, OPT);
        String pg;
        try {
            pg = ctx.activity("cobrar", in, OPT.retry(RetryPolicy.defaults().maxAttempts(5).nonRetryable("CartaoRecusado")));
        } catch (ActivityFailure f) {
            ctx.activity("liberarEstoque", in, OPT);
            return "cancelado (" + f.type + ")";
        }
        ctx.activity("emitirNota", pg, OPT);
        return "concluído";
    };

    /** Falha transitória, erro de negócio e indisponibilidade longa, com compensação no código. */
    static void scenario4_retry() {
        title("Cenário 4 — Retry com backoff, erro não repetível e compensação");
        String[][] cases = {
                {"503 nas 3 primeiras tentativas", "3"},
                {"cartão recusado (CartaoRecusado)", "R"},
                {"gateway fora do ar o tempo todo", "∞"}};
        System.out.println("  Política: inicial 1 s, ×2, teto 100 s, até 5 tentativas, CartaoRecusado não se repete.");
        for (String[] c : cases) {
            Engine e = pedidoEngine();
            e.deploy("Pedido", PEDIDO_COMPENSA);
            e.activity("liberarEstoque", x -> { x.work(100); return "liberado"; });
            e.activity("cobrar", x -> {
                x.work(300);
                if (c[1].equals("R")) throw new Activity.Error("CartaoRecusado", "saldo insuficiente");
                if (c[1].equals("∞") || x.attempt() <= 3) throw new Activity.Error("Indisponivel", "503");
                return "pg-ok";
            });
            e.start("pedido-1004", "Pedido", "1004");
            e.runUntilIdle();
            System.out.printf("  %s → %s em %s%n", c[0], e.run("pedido-1004").result(), Fmt.t(e.now()));
            for (String l : e.attemptsLog) if (l.startsWith("cobrar")) System.out.println("    " + l);
            System.out.println("    execuções: " + e.executions);
        }
        RetryPolicy p = RetryPolicy.defaults();
        StringBuilder sb = new StringBuilder();
        long acc = 0;
        for (int a = 1; a <= 10; a++) {
            acc += p.delayAfter(a);
            sb.append(Fmt.d(p.delayAfter(a))).append(a < 10 ? ", " : "");
        }
        System.out.printf("  Com o padrão (tentativas ilimitadas), as 10 primeiras esperas: %s → %s de espera acumulada;%n", sb, Fmt.d(acc));
        System.out.println("  depois, uma tentativa a cada 100 s até alguém consertar o gateway ou cancelar o workflow.");
    }

    /** schedule-to-start detecta fila sem worker; heartbeat detecta worker morto muito antes do start-to-close. */
    static void scenario5_timeouts() {
        title("Cenário 5 — Timeouts: fila sem worker e worker morto no meio de um lote");
        for (long sts : new long[]{0, 5 * MIN}) {
            Engine e = new Engine();
            e.deploy("Cobranca", (ctx, in) -> {
                try {
                    return ctx.activity("cobrar", in, OPT.queue("pagamentos", sts));
                } catch (ActivityFailure f) {
                    ctx.activity("avisarAtraso", in, OPT);
                    return "adiado (" + f.type + ")";
                }
            });
            e.activity("cobrar", c -> { c.work(300); return "pg-ok"; });
            e.activity("avisarAtraso", c -> { c.work(100); return "ok"; });
            e.stopWorkers("pagamentos");
            e.start("cobranca-1", "Cobranca", "1005");
            e.runUntil(20 * MIN);
            e.startWorkers("pagamentos");
            e.runUntilIdle();
            System.out.printf("  workers da fila \"pagamentos\" voltam em T+20 min; schedule-to-start %s → %s em %s%n",
                    sts == 0 ? "desligado" : Fmt.d(sts), e.run("cobranca-1").result(), Fmt.t(e.run("cobranca-1").history().events()
                            .get(e.run("cobranca-1").history().size() - 1).time()));
        }
        System.out.println();
        System.out.println("  Lote de 1.000 itens, 1 s por item; o worker morre no item 437 da primeira tentativa.");
        for (boolean beat : new boolean[]{false, true}) {
            int[] processed = {0};
            Engine e = new Engine();
            ActivityOptions o = ActivityOptions.of(1 * H).heartbeat(beat ? 30 * S : 0);
            e.deploy("Lote", (ctx, in) -> ctx.activity("reprocessarLote", in, o));
            e.activity("reprocessarLote", c -> {
                int from = c.lastHeartbeat() == null ? 0 : Integer.parseInt(c.lastHeartbeat());
                for (int i = from; i < 1000; i++) {
                    c.work(1 * S);
                    processed[0]++;
                    if (c.attempt() == 1 && i + 1 == 437) throw new Activity.WorkerCrash();
                    if (beat && (i + 1) % 10 == 0) c.heartbeat(Integer.toString(i + 1));
                }
                return "1000 itens";
            });
            e.start("lote-1", "Lote", "1000");
            e.runUntilIdle();
            System.out.printf("  %s:%n", beat ? "heartbeat a cada 10 itens, heartbeat timeout 30 s, start-to-close 1 h" : "sem heartbeat, start-to-close 1 h");
            for (String l : e.attemptsLog) System.out.println("    " + l);
            System.out.printf("    concluído em %s; itens processados no total: %s%n", Fmt.t(e.now()), n(processed[0]));
        }
    }

    /** Pedido com brinde: escolhe o brinde com aleatório do worker (quebra) ou com ctx.random (seguro). */
    static Workflow brinde(boolean safe) {
        return (ctx, in) -> {
            ctx.activity("reservarEstoque", in, OPT);
            int r = safe ? ctx.random(100) : ctx.unsafeRandom(100);
            ctx.activity(r < 50 ? "brindeCaneca" : "brindeCamiseta", in, OPT);
            ctx.activity("emitirNota", in, OPT);
            return "ok";
        };
    }

    /** Pedido que escolhe o envio pela hora: com o relógio do worker (quebra) ou com ctx.now (seguro). */
    static Workflow envio(boolean safe) {
        return (ctx, in) -> {
            ctx.activity("reservarEstoque", in, OPT);
            long t = safe ? ctx.now() : ctx.unsafeWallClock();
            ctx.activity(t < 1 * H ? "envioExpresso" : "envioNormal", in, OPT);
            ctx.sleep("aguardarEntrega", 2 * H);
            ctx.activity("pesquisaSatisfacao", in, OPT);
            return "ok";
        };
    }

    /** v2 do pedido: validarFraude entra entre reservar e cobrar, com ou sem getVersion. */
    static Workflow pedidoV2(boolean versioned) {
        return (ctx, in) -> {
            ctx.activity("reservarEstoque", in, OPT);
            boolean fraude = !versioned || ctx.getVersion("validar-fraude", 1) >= 1;
            if (fraude) ctx.activity("validarFraude", in, OPT);
            String pg = ctx.activity("cobrar", in, OPT);
            String nf = ctx.activity("emitirNota", pg, OPT);
            ctx.sleep("prazoDevolucao", 30 * D);
            ctx.activity("repassarVendedor", pg, OPT);
            return nf;
        };
    }

    static Engine simple(Engine e, String... names) {
        for (String nm : names) e.activity(nm, c -> { c.work(100); return nm + "-ok"; });
        return e;
    }

    static long blocked(Engine e) {
        return e.errors.size();
    }

    /** O que quebra no replay e como cada caso se conserta. */
    static void scenario6_determinism() {
        title("Cenário 6 — Determinismo: o código precisa pedir as mesmas coisas no replay");
        for (boolean safe : new boolean[]{false, true}) {
            Engine e = simple(new Engine(), "reservarEstoque", "brindeCaneca", "brindeCamiseta", "emitirNota");
            e.deploy("Brinde", brinde(safe));
            for (int i = 0; i < 10; i++) e.start("brinde-" + i, "Brinde", "" + i);
            e.runUntilIdle();
            System.out.printf("  brinde por %-24s 10 pedidos → %d travados por não determinismo%s%n",
                    safe ? "ctx.random (marcador):" : "aleatório do worker:", blocked(e), blocked(e) > 0 ? "; ex.: " + e.errors.get(0) : "");
        }
        for (boolean safe : new boolean[]{false, true}) {
            Engine e = simple(new Engine(), "reservarEstoque", "envioExpresso", "envioNormal", "pesquisaSatisfacao");
            e.deploy("Envio", envio(safe));
            e.start("envio-1", "Envio", "1");
            e.runUntilIdle();
            System.out.printf("  envio por %-25s %s%s%n", safe ? "ctx.now():" : "relógio do worker:",
                    e.run("envio-1").status(), blocked(e) > 0 ? " — " + e.errors.get(0) : " (envioExpresso nas duas execuções do código)");
        }
        System.out.println();
        System.out.println("  Deploy com 10 pedidos em voo (iniciados nos dias 0 a 9, todos no prazo de 30 d) e 5 pedidos novos depois:");
        for (boolean versioned : new boolean[]{false, true}) {
            Engine e = pedidoEngine();
            simple(e, "validarFraude");
            for (int d = 0; d < 10; d++) {
                e.runUntil(d * D);
                e.start("pedido-" + d, "Pedido", "" + d);
            }
            e.runUntil(10 * D);
            e.deploy("Pedido", pedidoV2(versioned));
            for (int i = 0; i < 5; i++) e.start("novo-" + i, "Pedido", "n" + i);
            e.runUntilIdle();
            long done = e.historySizesAtClose.size();
            System.out.printf("  %-28s concluídos %d, travados %d, validarFraude executada %d×%n",
                    versioned ? "v2 com getVersion:" : "v2 inserindo a atividade:", done, blocked(e), e.executions.getOrDefault("validarFraude", 0));
            if (blocked(e) > 0) {
                System.out.println("    primeiro erro: " + e.errors.get(0));
                System.out.println("    último erro:   " + e.errors.get(e.errors.size() - 1));
            }
        }
        System.out.println("  O deploy foi no dia 10; os erros só aparecem quando os timers disparam e o código é reexecutado.");
    }

    /** Assinatura que cobra todo mês por 10 anos: histórico único × continue-as-new a cada 12 meses. */
    static Workflow assinatura(int every) {
        return (ctx, in) -> {
            int start = Integer.parseInt(in);
            for (int m = start; m < 120; m++) {
                ctx.activity("cobrarMensalidade", Integer.toString(m), OPT);
                ctx.sleep("ciclo", 30 * D);
                if (every > 0 && (m + 1 - start) == every && m + 1 < 120) ctx.continueAsNew(Integer.toString(m + 1));
            }
            return "120 meses";
        };
    }

    static void scenario7_continueAsNew() {
        title("Cenário 7 — Histórico que cresce para sempre × continue-as-new");
        System.out.println("  Assinatura de 120 meses: cobrar, dormir 30 d, repetir. Replay completo em cada tarefa.");
        System.out.printf("  %-26s %5s %12s %10s %18s %20s%n", "", "runs", "maior hist.", "tarefas", "comandos relidos", "relidos na última");
        for (int every : new int[]{0, 12}) {
            Engine e = simple(new Engine(), "cobrarMensalidade");
            e.deploy("Assinatura", assinatura(every));
            e.start("assinatura-7", "Assinatura", "0");
            int lastReplay = 0;
            while (true) {
                int before = e.replayedCommands;
                if (e.runSteps(1) == 0) break;
                if (e.replayedCommands > before) lastReplay = e.replayedCommands - before;
            }
            int max = e.historySizesAtClose.stream().mapToInt(i -> i).max().orElse(0);
            System.out.printf("  %-26s %5d %12d %10s %18s %20d%n", every == 0 ? "um histórico só" : "continue-as-new a cada 12",
                    e.run("assinatura-7").runNo(), max, n(e.workflowTaskCount), n(e.replayedCommands), lastReplay);
        }
        System.out.println("  Sem continue-as-new, cada tarefa relê tudo: o custo total cresce com o quadrado do número de meses.");
        System.out.println("  Com cache no worker (sticky), o replay só acontece quando o cache se perde, mas aí relê o histórico inteiro.");
    }

    static final Workflow REEMBOLSO = (ctx, in) -> {
        ctx.setStatus("em análise");
        ctx.activity("analisar", in, ActivityOptions.of(10 * S));
        ctx.setStatus("aguardando aprovação desde " + Fmt.t(ctx.now()));
        String quem = ctx.awaitSignal("aprovar", 48 * H);
        if (quem == null) {
            ctx.setStatus("escalado");
            ctx.activity("escalarGerente", in, OPT);
            return "escalado ao gerente (prazo de 48 h venceu)";
        }
        ctx.setStatus("pagando");
        ctx.activity("pagarReembolso", in, OPT);
        return "pago, aprovado por " + quem;
    };

    /** Aprovação humana: sinal × prazo, sinal antes da espera e query que não grava nada. */
    static void scenario8_signals() {
        title("Cenário 8 — Sinais, prazo e query num reembolso que pede aprovação");
        String[] cases = {"sinal em T+5 h", "sem sinal", "sinal antes da espera"};
        for (String c : cases) {
            Engine e = new Engine();
            e.deploy("Reembolso", REEMBOLSO);
            e.activity("analisar", x -> { x.work(2 * S); return "ok"; });
            simple(e, "escalarGerente", "pagarReembolso");
            e.start("reembolso-8", "Reembolso", "8");
            if (c.equals("sinal antes da espera")) {
                e.runSteps(1);
                e.signal("reembolso-8", "aprovar", "bia");
                e.runUntilIdle();
            } else {
                e.runUntil(1 * H);
                int before = e.run("reembolso-8").history().size();
                String q = e.query("reembolso-8");
                if (c.equals("sinal em T+5 h")) System.out.printf("  query em T+1 h: \"%s\"; histórico com %d eventos antes e %d depois da query%n",
                        q, before, e.run("reembolso-8").history().size());
                if (c.equals("sinal em T+5 h")) {
                    e.runUntil(5 * H);
                    e.signal("reembolso-8", "aprovar", "ana");
                }
                e.runUntilIdle();
            }
            Engine.Run r = e.run("reembolso-8");
            Event last = r.history().events().get(r.history().size() - 1);
            System.out.printf("  %-22s → %s em %s (%d eventos)%n", c + ":", r.result(), Fmt.t(last.time()), r.history().size());
        }
        System.out.println("  O sinal que chega antes do awaitSignal fica no histórico e é entregue quando o código chega lá.");
    }
}
