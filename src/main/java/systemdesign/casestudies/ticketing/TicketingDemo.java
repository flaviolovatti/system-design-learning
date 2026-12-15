package systemdesign.casestudies.ticketing;

import static systemdesign.common.Console.title;

import java.util.List;
import java.util.Locale;

/**
 * Estudo de caso: reserva de ingressos, de ponta a ponta, em 8 cenários.
 * Acompanhe a saída junto com docs/casestudies/42-ticket-booking.html.
 */
public class TicketingDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_sameSeat();
        scenario3_opening();
        scenario4_holds();
        scenario5_counter();
        scenario6_waitingRoom();
        scenario7_bots();
        scenario8_payment();
    }

    /** Premissas declaradas, contas feitas aqui. */
    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas da abertura (premissas declaradas)");
        int seats = 50_000, people = 400_000, choosingS = 30, refreshEveryS = 2, mapKb = 40;
        double perPersonMapLoads = (double) choosingS / refreshEveryS;
        double mapLoadsPerS = people * perPersonMapLoads / 60;
        double gbPerS = mapLoadsPerS * mapKb / 1_000_000.0;
        System.out.printf("  premissas: %s lugares · %s pessoas no 1º minuto · cada uma passa %d s escolhendo e recarrega o mapa a cada %d s · mapa de %d KB%n",
                fmt(seats), fmt(people), choosingS, refreshEveryS, mapKb);
        System.out.printf("  pessoas por lugar: %.0f · cargas do mapa: %s/s · banda só do mapa: %.1f GB/s%n",
                (double) people / seats, fmt((long) mapLoadsPerS), gbPerS);
        System.out.printf("  escritas: no máximo 1 reserva por lugar vendido + as que batem em lugar tomado; leituras do mapa: %.0f por lugar%n",
                people * perPersonMapLoads / seats);
        System.out.println("  » O problema não é a quantidade total de escritas (50 mil vendas cabem em qualquer banco), é a disputa:");
        System.out.println("    centenas de milhares querendo as mesmas linhas no mesmo minuto, e o mapa sendo lido 100 mil vezes por segundo.");
    }

    static void scenario2_sameSeat() {
        title("Cenário 2 — 1.000 compradores clicam no assento A-1 nos mesmos 100 ms");
        System.out.printf("  %-14s %11s %12s %10s %14s %9s %8s %8s %8s%n", "", "confirmados", "dono final", "conflitos",
                "esperaram lock", "idas ao BD", "p50", "p99", "máx");
        for (SameSeatRace.Strategy s : SameSeatRace.Strategy.values()) {
            SameSeatRace.Result r = SameSeatRace.run(s, 1_000, 100, 42);
            System.out.printf("  %-14s %11d %12s %10d %14d %9s %6.1fms %6.1fms %6.0fms%n", label(s), r.confirmed(), "comprador " + r.finalOwner(),
                    r.conflicts(), r.waitedForLock(), fmt(r.roundTrips()), r.p50Ms(), r.p99Ms(), r.maxMs());
        }
        System.out.println("  » Ler e depois gravar: todos que leram FREE antes da primeira escrita recebem \"confirmado\" pelo mesmo assento.");
        System.out.println("  » FOR UPDATE acerta, mas enfileira os 1.000 na mesma linha: o último espera 5 s para descobrir que perdeu.");
        System.out.println("  » O UPDATE condicional resolve em uma ida ao banco: o banco decide quem ganha e os outros recebem 0 linhas.");
    }

    static void scenario3_opening() {
        title("Cenário 3 — A abertura: 50 mil lugares em 10 setores, 200 mil compradores no 1º minuto");
        System.out.printf("  %-34s %8s %9s %10s %10s %10s %15s%n", "", "vendidos", "esgotou", "cliques", "conflitos", "desistiram", "leituras do mapa");
        Object[][] cases = {
                {OpeningSale.Strategy.MELHOR_DO_MAPA, 1_000.0}, {OpeningSale.Strategy.MELHOR_DO_MAPA, 0.0},
                {OpeningSale.Strategy.ALEATORIO_TOP, 5_000.0}, {OpeningSale.Strategy.ALEATORIO_TOP, 1_000.0},
                {OpeningSale.Strategy.ALEATORIO_TOP, 0.0}, {OpeningSale.Strategy.SERVIDOR, 0.0}};
        for (Object[] c : cases) {
            OpeningSale.Strategy s = (OpeningSale.Strategy) c[0];
            double ttl = (double) c[1];
            OpeningSale.Result r = OpeningSale.run(s, ttl, 200_000, 7);
            String name = switch (s) {
                case MELHOR_DO_MAPA -> "app escolhe o melhor do mapa";
                case ALEATORIO_TOP -> "pessoa escolhe entre os 100 melhores";
                case SERVIDOR -> "servidor escolhe o melhor livre";
            };
            String cache = s == OpeningSale.Strategy.SERVIDOR ? "sem mapa" : ttl == 0 ? "mapa ao vivo" : "cache " + (int) (ttl / 1000) + " s";
            System.out.printf("  %-34s %8s %9s %10s %10s %10s %15s%n", name + " · " + cache, fmt(r.sold()),
                    Double.isNaN(r.soldOutAtS()) ? "não" : String.format("%.1f s", r.soldOutAtS()), fmt(r.clicks()), fmt(r.conflicts()),
                    fmt(r.gaveUp()), fmt(r.mapReads()));
        }
        System.out.println("  conflito = clique num assento que já tinha sido pego · desistiram = 5 conflitos seguidos com lugares sobrando");
        System.out.println("  » Nunca há venda dupla (o clique é um UPDATE condicional). O que se perde é gente frustrada e cliques inúteis.");
        System.out.println("  » Quando o app escolhe por todos, todos escolhem o MESMO lugar: um ganha e os outros batem nele.");
        System.out.println("  » Mapa ao vivo diminui os conflitos e custa uma leitura no banco por visualização; o cache poupa o banco e erra mais.");
    }

    static void scenario4_holds() {
        title("Cenário 4 — Reserva temporária: 30% de quem reserva desiste sem avisar");
        System.out.printf("  %-8s %14s %14s %14s %28s %16s %10s %12s%n", "hold", "vendidos 10 min", "vendidos 20 min", "vendidos 42 min",
                "\"esgotado\" com lugar preso", "pagaram depois", "estornos", "revendidos");
        for (double h : new double[]{2, 5, 10, 20}) {
            HoldSimulation.Result r = HoldSimulation.run(h, 11);
            System.out.printf("  %-8s %14s %14s %14s %28s %16s %10s %12s%n", (int) h + " min", fmt(r.soldAt10()), fmt(r.soldAt20()), fmt(r.soldAt42()),
                    fmt(r.turnedAwayWhileHeld()), fmt(r.latePayments()), fmt(r.lateRefunds()), fmt(r.resoldAfterExpiry()));
        }
        System.out.println("  quem paga leva de 1 a 6 min · 150 mil chegam nos 2 primeiros minutos, depois 20 por segundo");
        System.out.println("  » Hold longo: lugares presos por quem foi embora, e quem chega ouve \"esgotado\" à toa.");
        System.out.println("  » Hold curto: o lugar volta cedo, mas quem paga devagar perde o lugar no meio do pagamento (estorno).");
        System.out.println("  » A expiração é uma roda de tempo com um balde por segundo: cada hold custa O(1) para agendar e vencer.");
    }

    static void scenario5_counter() {
        title("Cenário 5 — Pista sem lugar marcado: 20 mil ingressos num contador, 30 mil pedidos a 10 mil/s");
        System.out.printf("  %-16s %9s %9s %10s %10s %18s %22s %22s %8s%n", "sub-contadores", "vendidos", "esgotou", "p50", "p99",
                "tentativas/compra", "(últimas mil compras)", "tentativas/\"esgotado\"", "a mais");
        for (int n : new int[]{1, 4, 16, 64}) {
            ShardedCounter.Result r = ShardedCounter.run(n, 20_000, 30_000, 10_000, 5);
            System.out.printf("  %-16d %9s %8.1fs %8.0fms %8.0fms %18.2f %22.2f %22.1f %8d%n", n, fmt(r.sold()), r.soldOutS(), r.p50Ms(), r.p99Ms(),
                    r.triesPerSale(), r.triesLastThousand(), r.triesPerSoldOutAnswer(), r.oversold());
        }
        System.out.println("  cada decremento trava a linha por 2 ms (até o COMMIT): uma linha só faz ~500 por segundo");
        System.out.println("  » Dividir em N linhas multiplica a vazão; nunca vende a mais, porque cada linha tem o seu \"restantes > 0\".");
        System.out.println("  » Os sub-contadores esvaziam quase juntos (cada pedido sorteia um), então quem compra raramente tenta mais de um.");
        System.out.println("  » O custo aparece depois: sem um aviso global de \"esgotado\", cada pedido atrasado varre os N antes de saber.");
        System.out.println("    E \"restam X\" passa a exigir somar N linhas (ou um total aproximado, atualizado a cada segundo).");
    }

    static void scenario6_waitingRoom() {
        title("Cenário 6 — Sala de espera: 300 mil pessoas na abertura, backend de 1.000 req/s (4 por compra)");
        WaitingRoom.Result no = WaitingRoom.withoutQueue(3), yes = WaitingRoom.withQueue();
        System.out.printf("  %-20s %8s %8s %8s %9s %20s %16s %12s%n", "", "1 min", "2 min", "5 min", "10 min", "pico oferecido/s", "reservas vencidas", "esgotou");
        for (WaitingRoom.Result r : List.of(no, yes)) {
            System.out.printf("  %-20s %8s %8s %8s %9s %20s %16s %12s%n", r.label(), fmt(r.purchasesAtMin()[1]), fmt(r.purchasesAtMin()[2]),
                    fmt(r.purchasesAtMin()[5]), fmt(r.purchasesAtMin()[10]), fmt((long) r.peakOfferedPerS()), fmt(r.expiredHolds()),
                    Double.isNaN(r.soldOutS()) ? "não" : String.format("%.0f s", r.soldOutS()));
        }
        System.out.printf("  compras concluídas (25 mil esgotam os 50 mil lugares) · sem fila, %s desistiram depois de 5 min de erros%n", fmt(no.abandoned()));
        System.out.println("  » Sem fila, o backend gasta a capacidade em passos de compras que nunca terminam: a reserva vence entre um erro e outro.");
        System.out.println("  » Com fila, entra só quem cabe: o backend recebe exatamente o que aguenta e cada compra que começa termina.");
        int window = 30 * 60, winners = 25_000;
        double fifoEarly = Math.min(1.0, 3.0 * 60 / (window * (double) winners / 300_000));
        System.out.printf("  justiça, com as 300 mil chegando nos 30 min antes da abertura: com FIFO, %.0f%% dos vencedores chegaram nos primeiros 3 min;%n", 100 * fifoEarly);
        System.out.printf("  com sorteio da ordem na abertura, %.0f%% (a mesma fração de quem chegou nesse período).%n", 100 * 3.0 / 30);
    }

    static void scenario7_bots() {
        title("Cenário 7 — Robôs: 40 operadores com 50 contas, tentando a cada 50 ms (pessoas: a cada 2 a 4 s)");
        System.out.printf("  %-44s %16s %12s %20s%n", "", "ingressos p/ robôs", "% do total", "tentativas negadas");
        List<WaitingRoom.BotResult> rs = List.of(
                WaitingRoom.bots("sem proteção", 0, false, 50, 9),
                WaitingRoom.bots("limite de 4 ingressos por conta", 4, false, 50, 9),
                WaitingRoom.bots("limite de 4 + token bucket por conta", 4, true, 50, 9),
                WaitingRoom.bots("+ 1 conta verificada por operador", 4, true, 1, 9));
        for (WaitingRoom.BotResult r : rs) {
            System.out.printf("  %-44s %16s %11.1f%% %20s%n", r.label(), fmt(r.ticketsToBots()), 100.0 * r.ticketsToBots() / r.ticketsTotal(),
                    fmt(r.botDenied()));
        }
        System.out.println("  token bucket: rajada de 2, uma tentativa a cada 3 s por conta (o ritmo de uma pessoa)");
        System.out.println("  » Robôs ganham por volume: 20 tentativas por segundo contra uma a cada 3 s. O limite por conta corta o volume,");
        System.out.println("    mas 2.000 contas ainda são 2.000 \"pessoas\". O que segura de verdade é limitar contas (verificação, pré-cadastro).");
    }

    static void scenario8_payment() {
        title("Cenário 8 — Pagar depois de reservar: 10 mil reservas (88% aprovam, 8% recusam, 4% timeout)");
        System.out.printf("  %-44s %22s %20s %18s %14s%n", "", "assento-minutos parados", "pagou e ficou sem", "confirmados", "p99 resolver");
        for (PaymentSaga.Strategy s : PaymentSaga.Strategy.values()) {
            PaymentSaga.Result r = PaymentSaga.run(s, 10_000, 13);
            String name = switch (s) {
                case ESPERAR_O_HOLD -> "sem compensação: espera o hold de 10 min";
                case SOLTAR_NA_HORA -> "compensa na hora (recusa e timeout)";
                case CONSULTAR -> "compensa na recusa; no timeout, consulta";
            };
            System.out.printf("  %-44s %22s %20s %18s %13.0fs%n", name, fmt((long) r.idleSeatMinutes()), fmt(r.paidWithoutSeat()), fmt(r.confirmed()), r.p99ResolveS());
        }
        System.out.println("  metade dos timeouts tinha cobrado de verdade · consulta pelo status com a chave de idempotência leva 60 s");
        System.out.println("  » Soltar no timeout é rápido e às vezes errado: o cliente pagou, o lugar foi para outro, e sobra um estorno.");
        System.out.println("  » Timeout não é recusa. A saga compensa quando sabe que falhou; quando não sabe, pergunta antes de desfazer.");
    }

    static String label(SameSeatRace.Strategy s) {
        return switch (s) {
            case LER_E_GRAVAR -> "ler e gravar";
            case FOR_UPDATE -> "FOR UPDATE";
            case OTIMISTA -> "otimista";
            case CONDICIONAL -> "condicional";
        };
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
