package systemdesign.partitioning.actors;

import static systemdesign.common.Console.title;

import java.util.Locale;

/**
 * Demo de atores virtuais (estilo Orleans): turnos sem lock, reentrância e deadlock, ativação sob demanda e
 * desativação por ociosidade, placement e diretório, ativação única com queda e partição de silo, ator quente,
 * timer × reminder e a entrada de um silo novo. Acompanhe com docs/partitioning/87-virtual-actors.html.
 */
public class VirtualActorsDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_turns();
        scenario2_reentrancy();
        scenario3_lifecycle();
        scenario4_placement();
        scenario5_failover();
        scenario6_hotActor();
        scenario7_reminders();
        scenario8_newSilo();
    }

    static String ms(long us) {
        return Fmt.ms(us);
    }

    static void scenario1_turns() {
        title("Cenário 1 — Um turno por vez: o estado do ator não precisa de lock");
        System.out.println("Roteiro: 3 clientes mandam inc ao contador C em 0, 0,2 e 0,4 ms. Rede 0,5 ms; ativar C");
        System.out.println("(carregar o estado) leva 5 ms; o turno lê o valor, espera o banco 2 ms e grava valor + 1.");
        for (boolean re : new boolean[]{false, true}) {
            Runtime rt = TurnScenarios.counterScript(re);
            System.out.println();
            System.out.println(re ? "Reentrante (equivale a um objeto compartilhado sem lock, com await no meio):" : "Não reentrante (padrão do Orleans):");
            rt.traceLog.forEach(l -> System.out.println("  " + l));
            System.out.println("  → valor final " + rt.actors.get("C").state + " de 3");
        }
        System.out.println();
        System.out.println("Carga: 50 clientes em laço fechado, 20 incrementos cada (1000), E/S de 1 a 3 ms no turno.");
        System.out.printf("%-34s %8s %8s %10s %10s %10s %10s%n", "modo", "final", "perdidos", "duração", "pedidos/s", "p50", "p99");
        Object[][] rows = {{"sem turno (await intercalado)", true, 1}, {"1 ator (turno único)", false, 1}, {"10 atores, 1 por chave", false, 10}};
        for (Object[] r : rows) {
            TurnScenarios.CounterResult c = TurnScenarios.counterLoad((boolean) r[1], (int) r[2], 87);
            System.out.printf("%-34s %8d %8d %10s %10.0f %10s %10s%n", r[0], c.finalValue(), c.ops() - c.finalValue(),
                    ms(c.durationUs()), c.ops() / (c.durationUs() / 1e6), ms(c.p50()), ms(c.p99()));
        }
        System.out.println("Um ator serializa o próprio estado: é correto sem lock, mas a vazão de UM ator é 1 / duração do turno.");
    }

    static void scenario2_reentrancy() {
        title("Cenário 2 — Reentrância: deadlock em ciclo × intercalação que quebra invariantes");
        System.out.println("A.start chama B.ping, que chama A.pong. Timeout de chamada: 30 s (premissa).");
        for (boolean re : new boolean[]{false, true}) {
            Runtime rt = new Runtime();
            rt.tracing = true;
            TurnScenarios.CallResult c = TurnScenarios.cycle(re, rt);
            System.out.println();
            System.out.println(re ? "A reentrante:" : "A não reentrante:");
            rt.traceLog.forEach(l -> System.out.println("  " + l));
            System.out.println("  → cliente recebe " + (c.value() == Runtime.TIMEOUT ? "TIMEOUT" : String.valueOf(c.value())) + " em " + ms(c.latencyUs()));
        }
        System.out.println();
        System.out.println("Saque: saldo 100, dois saques de 80 em 0 e 1 ms; o turno confere o saldo, espera a checagem");
        System.out.println("de fraude (5 ms) e debita.");
        String[] names = {"não reentrante", "reentrante (confere, espera, debita)", "reentrante (reserva antes de esperar)"};
        TurnScenarios.Withdraw[] modes = TurnScenarios.Withdraw.values();
        for (int i = 0; i < modes.length; i++) {
            Runtime rt = TurnScenarios.withdrawScript(modes[i]);
            System.out.println();
            System.out.println(names[i] + ":");
            rt.traceLog.forEach(l -> System.out.println("  " + l));
            System.out.println("  → saldo final " + rt.actors.get("Conta").state);
        }
        System.out.println();
        System.out.println("Carga: 1000 contas com 100; cada uma recebe de 2 a 4 saques de 30 a 80 em 20 ms.");
        System.out.printf("%-40s %8s %12s %12s %10s%n", "modo", "saques", "recusados", "negativas", "menor saldo");
        for (int i = 0; i < modes.length; i++) {
            TurnScenarios.WithdrawLoad w = TurnScenarios.withdrawLoad(modes[i], 87);
            System.out.printf("%-40s %8d %12d %12d %10d%n", names[i], w.requests(), w.rejected(), w.overdrawn(), w.minBalance());
        }
    }

    static void scenario3_lifecycle() {
        title("Cenário 3 — Ativação sob demanda e desativação por ociosidade");
        System.out.println("20.000 atores (Zipf s = 1), 200 pedidos/s por 2 h. Quente: 2 ms. Frio: + 1 ms de diretório");
        System.out.println("+ carga do estado (5 ms + exponencial de média 5 ms). 50 KB por ativação (premissa).");
        System.out.printf("%-12s %10s %9s %9s %12s %8s %10s %8s %9s %9s%n", "ociosidade", "pedidos", "frios", "cargas", "na memória", "pico", "memória", "p50", "p99", "p99,9");
        long[] idles = {30_000_000L, 120_000_000L, 900_000_000L, 3_600_000_000L, Long.MAX_VALUE};
        String[] labels = {"30 s", "2 min", "15 min", "1 h", "nunca"};
        for (int i = 0; i < idles.length; i++) {
            Lifecycle.Result r = Lifecycle.run(idles[i], 87);
            System.out.printf("%-12s %10d %8.2f%% %9d %12.0f %8d %7.0f MB %8s %9s %9s%n", labels[i], r.requests(), r.coldPct(),
                    r.loads(), r.avgResident(), r.peakResident(), r.avgMb(), ms(r.p50()), ms(r.p99()), ms(r.p999()));
        }
        System.out.println("Ociosidade curta economiza memória e paga em cargas de estado e na cauda; \"nunca\" mantém quase todos.");
    }

    static void scenario4_placement() {
        title("Cenário 4 — Placement e diretório: onde ativar e como achar");
        System.out.println("8 silos, 400 partidas, 8.000 jogadores (20 por partida); cada jogador recebe 1 msg/s do cliente");
        System.out.println("e manda 1 msg/s à partida. Carga = mensagens/s tratadas por silo (média 2000).");
        String[] gl = {"gateway aleatório", "gateway por partida", "gateway desigual (30% num silo)"};
        String[] sl = {"aleatório", "preferir local", "hash do id", "menos ativações de 2"};
        Placement.Gateways[] gws = Placement.Gateways.values();
        for (int g = 0; g < gws.length; g++) {
            System.out.println();
            System.out.println(gl[g] + ":");
            System.out.printf("  %-22s %16s %16s %12s %14s%n", "placement", "cliente remoto", "partida remota", "carga máx", "ativações máx");
            Placement.Strategy[] ss = Placement.Strategy.values();
            for (int s = 0; s < ss.length; s++) {
                Placement.Result r = Placement.run(ss[s], gws[g], 87);
                System.out.printf("  %-22s %15.1f%% %15.1f%% %6d (%.2f×) %13.2f×%n", sl[s], r.remoteClientPct(), r.remoteGamePct(),
                        r.maxLoad(), r.loadMaxOverAvg(), r.actsMaxOverAvg());
            }
        }
        Placement.Directory d = Placement.directory(Placement.Gateways.RANDOM, 87);
        System.out.println();
        System.out.printf("Diretório (dono da entrada = rendezvous do id): %d chamadas/s precisam saber o silo do ator.%n", d.callsPerSec());
        System.out.printf("  sem cache: %d consultas remotas ao diretório por segundo (%.1f%%)%n", d.remoteLookupsPerSecNoCache(),
                100.0 * d.remoteLookupsPerSecNoCache() / d.callsPerSec());
        System.out.printf("  com cache no silo que chama: %d consultas para aquecer, depois 0 por segundo%n", d.lookupsToWarmCache());
        System.out.printf("  entradas por silo: o mais carregado tem %.2f× a média%n", d.ownerMaxOverAvg());
    }

    static void scenario5_failover() {
        title("Cenário 5 — Ativação única quando um silo cai ou fica isolado");
        System.out.println("5 silos, 1000 contadores, 2000 incrementos/s por 120 s, gateway aleatório.");
        System.out.println("Queda: silo 2 morre em 20 s, declarado morto em 30 s. Partição: silo 4 isolado em 40 s,");
        System.out.println("declarado morto pelos outros em 50 s, descobre e para em 55 s.");
        System.out.printf("%-10s %-24s %9s %10s %12s %10s %10s %9s %11s%n", "falha", "persistência", "aceitos", "gateway ↓", "inalcançável", "conflitos", "perdidos", "duplos", "reativações");
        String[] pl = {"grava a cada pedido+ETag", "grava a cada pedido", "a cada 10 s + ETag"};
        for (Failover.Fault f : Failover.Fault.values()) {
            for (Failover.Persist p : Failover.Persist.values()) {
                Failover.Result r = Failover.run(f, p, 87);
                System.out.printf("%-10s %-24s %9d %10d %12d %10d %10d %9d %11d%n", f == Failover.Fault.CRASH ? "queda" : "partição",
                        pl[p.ordinal()], r.acked(), r.failGateway(), r.failUnreachable(), r.conflicts(), r.lost(), r.duplicated(), r.reactivations());
            }
        }
        System.out.println("perdidos = incrementos confirmados ao cliente que não estão no banco no fim.");
    }

    static void scenario6_hotActor() {
        title("Cenário 6 — Ator quente: um ator só faz um turno por vez");
        System.out.println("Chegadas de Poisson por 10 s; cada pedido custa 1 ms de CPU no ator (capacidade: 1000/s).");
        System.out.printf("%-34s %8s %12s %10s %10s %10s %10s%n", "configuração", "pedidos/s", "atendidos/s", "p50", "p99", "fila máx", "leituras");
        double[] loads = {400, 800, 950, 1200, 2000};
        for (double l : loads) {
            TurnScenarios.HotResult r = TurnScenarios.hot(TurnScenarios.Hot.ONE, l, 87);
            System.out.printf("%-34s %8.0f %12.1f %10s %10s %10d %10s%n", "1 ator", l, r.throughput(), ms(r.p50()), ms(r.p99()), r.maxQueue(), "—");
        }
        TurnScenarios.HotResult w = TurnScenarios.hot(TurnScenarios.Hot.STATELESS_4, 2000, 87);
        System.out.printf("%-34s %8.0f %12.1f %10s %10s %10d %10s%n", "stateless worker, 4 cópias", 2000.0, w.throughput(), ms(w.p50()), ms(w.p99()), w.maxQueue(), "—");
        TurnScenarios.HotResult s = TurnScenarios.hot(TurnScenarios.Hot.SHARDED_8, 2000, 87);
        System.out.printf("%-34s %8.0f %12.1f %10s %10s %10d %10d%n", "contador em 8 pedaços + agregador", 2000.0, s.throughput(), ms(s.p50()), ms(s.p99()), s.maxQueue(), s.extraMsgs());
        System.out.println("Acima de 1000/s a fila de um ator só cresce; dividir o trabalho é a única saída.");
    }

    static void scenario7_reminders() {
        title("Cenário 7 — Timer × reminder para uma tarefa diária");
        System.out.println("1000 atores em 4 silos, uma tarefa por dia em horário próprio, 3 dias (3000 esperadas).");
        System.out.println("Uma chamada a cada 6 h em média; ociosidade de 15 min; silo 1 cai em 36 h (detecção 10 s).");
        System.out.printf("%-26s %10s %9s %16s %10s %16s %11s%n", "abordagem", "executadas", "perdidas", "antes da 1ª cham.", "atrasadas", "ativações frias", "na memória");
        String[] labels = {"timer", "timer + nunca desativar", "reminder"};
        for (Reminders.Mode m : Reminders.Mode.values()) {
            Reminders.Result r = Reminders.run(m, 87);
            System.out.printf("%-26s %10d %9d %16d %10d %16d %11.0f%n", labels[m.ordinal()], r.executed(), r.missed(), r.missedBeforeFirstCall(), r.late(), r.coldByReminder(), r.avgResident());
        }
    }

    static void scenario8_newSilo() {
        title("Cenário 8 — Um silo novo entra: diretório e ativações");
        Rebalance.Moved mv = Rebalance.directoryMoves();
        System.out.printf("Entradas de diretório (%d ids) que mudam de dono de 4 para 5 silos:%n", mv.ids());
        System.out.printf("  rendezvous: %d (%.1f%%)   hash mod N: %d (%.1f%%)%n", mv.rendezvous(), 100.0 * mv.rendezvous() / mv.ids(),
                mv.modulo(), 100.0 * mv.modulo() / mv.ids());
        System.out.println();
        System.out.println("Ativações: 4 × 10.000; a cada minuto 1/15 sai por ociosidade e é substituída por uma nova.");
        System.out.printf("%-28s %8s %8s %8s %8s %8s %14s %12s%n", "placement das novas", "1 min", "5 min", "15 min", "30 min", "60 min", "até ≤ 1,10×", "frias extra");
        String[] labels = {"aleatório", "menos ativações de 2", "forçado (desativa o excesso)"};
        for (Rebalance.Mode m : Rebalance.Mode.values()) {
            Rebalance.Result r = Rebalance.run(m, 87);
            double[] a = r.ratioAt();
            System.out.printf("%-28s %7.2f× %7.2f× %7.2f× %7.2f× %7.2f× %14s %12d%n", labels[m.ordinal()], a[0], a[1], a[2], a[3], a[4],
                    r.minutesTo110() < 0 ? "não chegou" : r.minutesTo110() + " min", r.forcedCold());
        }
        System.out.println("(razão = silo mais carregado / média)");
    }
}
