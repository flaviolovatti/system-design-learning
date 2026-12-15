package systemdesign.casestudies.chat;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Estudo de caso: chat com presença online, em 8 cenários.
 * Acompanhe a saída junto com docs/casestudies/34-chat-presence.html.
 */
public class ChatDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_transports();
        scenario3_routing();
        scenario4_delivery();
        scenario5_offline();
        scenario6_groups();
        scenario7_presence();
        scenario8_reconnectStorm();
    }

    /** Ordem de grandeza: conexões, mensagens por segundo, servidores, armazenamento. */
    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas: 50 milhões de usuários ativos por dia");
        long dau = 50_000_000L;
        double msgsPerUser = 40, peakFactor = 3, onlineAtPeak = 0.2, perServer = 100_000, bytesPerMsg = 200, memPerConnKb = 20;
        double perSec = dau * msgsPerUser / 86_400;
        double conns = dau * onlineAtPeak;
        double srv = Math.ceil(conns / perServer);
        double perDayGb = dau * msgsPerUser * bytesPerMsg / 1e9;
        System.out.printf("  mensagens: %s/dia → %s/s em média, %s/s no pico (×%.0f)%n", fmt(dau * msgsPerUser), fmt(perSec), fmt(perSec * peakFactor), peakFactor);
        System.out.printf("  conexões abertas no pico (%.0f%% online): %s%n", onlineAtPeak * 100, fmt(conns));
        System.out.printf("  servidores de conexão a %s conexões cada: %.0f (+ folga para perder um sem reconectar todos nos outros)%n", fmt(perServer), srv);
        System.out.printf("  memória por servidor: %s conexões × ~%.0f KB = %.1f GB%n", fmt(perServer), memPerConnKb, perServer * memPerConnKb / 1024 / 1024);
        System.out.printf("  armazenamento: %.0f GB/dia de mensagens (%.0f bytes cada) → %.0f TB/ano%n", perDayGb, bytesPerMsg, perDayGb * 365 / 1000);
        System.out.println("  » O gargalo não é a vazão de mensagens (dezenas de milhares por segundo): é manter 10 milhões de conexões abertas.");
    }

    /** Polling × long polling × WebSocket: requisições, vazias e atraso. */
    static void scenario2_transports() {
        title("Cenário 2 — Como o servidor avisa: 10 mil usuários, 30 mensagens/hora cada, 1 hora");
        List<Transports.Result> rs = List.of(
                Transports.polling(10_000, 1, 30, 5, 1),
                Transports.polling(10_000, 1, 30, 30, 1),
                Transports.longPolling(10_000, 1, 30, 30, 2),
                Transports.webSocket(10_000, 1, 30, 3));
        System.out.printf("  %-30s %18s %14s %16s %14s%n", "", "req ou frames/h", "vazias", "atraso médio", "KB/h por usuário");
        for (Transports.Result r : rs) {
            System.out.printf("  %-30s %18.0f %13.1f%% %13.0f ms %14.1f%n", r.name(), r.requestsPerUserHour(), r.emptyPct(), r.avgDelayMs(), r.kbPerUserHour());
        }
        System.out.println("  (para o WebSocket, \"vazias\" são os pings que mantêm a conexão viva)");
        System.out.println("  » Polling troca atraso por desperdício: de 5 em 5 s, ~96% das requisições voltam vazias; de 30 em 30 s, a mensagem espera 15 s.");
        System.out.println("  » Long polling entrega na hora, mas com uma mensagem a cada 2 min, ~78% das requisições ainda acabam em timeout vazio,");
        System.out.println("    e cada uma carrega cabeçalhos HTTP: 99 KB/h por usuário, contra 7 KB/h da conexão aberta.");
    }

    /** Em qual servidor está o destinatário: registro de sessões + pub/sub. */
    static void scenario3_routing() {
        title("Cenário 3 — Roteamento: 2.000 usuários em 20 servidores, 10 mil mensagens em conversas 1:1");
        System.out.printf("  %-42s %22s %10s%n", "", "mensagens entre servidores", "por envio");
        for (boolean registry : new boolean[]{false, true}) {
            Sim sim = new Sim(5);
            ChatSystem chat = new ChatSystem(sim, 20);
            chat.useRegistry = registry;
            setupPairs(chat, sim, 2_000, 20);
            Random rnd = new Random(6);
            for (int i = 0; i < 10_000; i++) {
                int a = rnd.nextInt(1000);
                chat.send("u" + (2 * a), "dm-" + a, "oi");
            }
            sim.runAll();
            System.out.printf("  %-42s %22s %10.2f%n", registry ? "com registro de sessões (usuário → servidor)" : "sem registro: avisa todos os servidores",
                    fmt(chat.interServer), chat.interServer / 10_000.0);
        }
        System.out.println("  » Com o registro, cada mensagem vai só ao servidor do destinatário (ou a nenhum, se estiverem no mesmo: 1 em 20).");
        System.out.println("  » O registro é um mapa usuário → servidor (num Redis, por exemplo), atualizado a cada conexão e desconexão.");
    }

    /** Rede de celular perde 20%: ack, reenvio, deduplicação e ordem. */
    static void scenario4_delivery() {
        title("Cenário 4 — Entrega confiável: 200 mensagens de Ana para Bia, 20% de perda (mensagens E acks), reenvio após 1 s");
        System.out.printf("  %-34s %8s %10s %16s %16s %10s %10s%n", "", "envios", "reenvios", "duplicatas", "fora de ordem", "p50", "p99");
        for (int mode = 0; mode < 3; mode++) {
            Sim sim = new Sim(11);
            ChatSystem chat = new ChatSystem(sim, 2);
            chat.linkLoss = 0.2;
            chat.conversation("dm-ana-bia", List.of("ana", "bia"));
            chat.connect("ana", 0);
            chat.connect("bia", 1);
            ChatSystem.Client bia = chat.client("bia");
            bia.dedupe = mode != 0;
            bia.reorder = mode == 2;
            for (int i = 0; i < 200; i++) {
                int n = i;
                sim.at(i * 50.0, () -> chat.send("ana", "dm-ana-bia", "msg " + n));   // 20 por segundo
            }
            sim.runAll();
            List<Double> lat = chat.deliveryLatencies();
            String label = mode == 0 ? "sem dedup, mostra ao chegar" : mode == 1 ? "dedup pelo id, mostra ao chegar" : "dedup + ordem por sequência";
            long dups = mode == 0 ? bia.duplicatesShown : bia.duplicatesIgnored;
            System.out.printf("  %-34s %8d %10d %10d %s %16d %8.0f ms %7.0f ms%n", label, chat.linkSends, chat.resends, dups, mode == 0 ? "na tela" : "ignor.", bia.outOfOrderShown,
                    lat.get(lat.size() / 2), lat.get((int) (lat.size() * 0.99)));
            if (mode == 2) {
                long delivered = chat.delivered.size(), read = chat.read.size();
                boolean inOrder = true;
                for (int i = 1; i < bia.shown.size(); i++) if (bia.shown.get(i).seq() != bia.shown.get(i - 1).seq() + 1) inOrder = false;
                System.out.printf("  na tela da Bia: %d mensagens, %s, sem repetição · estados para a Ana: %d enviadas, %d entregues, %d lidas%n",
                        bia.shown.size(), inOrder ? "1 a 200 em ordem" : "FORA DE ORDEM", 200, delivered, read);
            }
        }
        System.out.println("  » Reenviar até o ack garante que chega (pelo menos uma vez). Ack perdido = mensagem repetida: o id resolve (como no 14).");
        System.out.println("  » Reenvio também embaralha a ordem: a 6 chega antes da 5 reenviada. A sequência por conversa reordena, ao custo de esperar o buraco.");
    }

    /** Bia fica offline 10 min: push, e na volta sincroniza a partir da última sequência que tem. */
    static void scenario5_offline() {
        title("Cenário 5 — Offline: Bia fica 10 minutos sem conexão enquanto Ana manda 30 mensagens");
        Sim sim = new Sim(21);
        ChatSystem chat = new ChatSystem(sim, 2);
        chat.conversation("dm-ana-bia", List.of("ana", "bia"));
        chat.connect("ana", 0);
        chat.connect("bia", 1);
        for (int i = 0; i < 5; i++) chat.send("ana", "dm-ana-bia", "antes " + i);
        sim.runUntil(2_000);
        chat.disconnect("bia");
        long pushesBefore = chat.pushes;
        for (int i = 0; i < 30; i++) {
            int n = i;
            sim.at(10_000 + i * 20_000.0, () -> chat.send("ana", "dm-ana-bia", "durante " + n));
        }
        sim.runUntil(602_000);
        ChatSystem.Client bia = chat.client("bia");
        long had = bia.contiguous.get("dm-ana-bia");
        long sendsBefore = chat.linkSends;
        chat.connect("bia", 0);
        sim.runAll();
        System.out.printf("  antes de cair, Bia tinha até a sequência %d · enquanto offline: %d pushes, 0 entregas%n", had, chat.pushes - pushesBefore);
        System.out.printf("  ao reconectar (agora no servidor 0), pede \"tudo depois da %d\": recebe %d mensagens em %d envios, em ordem: %s%n",
                had, bia.shown.size() - 5, chat.linkSends - sendsBefore, bia.shown.get(5).text() + " … " + bia.shown.get(bia.shown.size() - 1).text());
        System.out.println("  » A mensagem fica guardada no servidor; a conexão só acelera a entrega. Quem volta pede o que falta pela sequência.");
        System.out.println("  » O push (APNs/FCM) só acorda o app; a mensagem em si vem pela sincronização.");
    }

    /** Grupo grande: fan-out por membro × por servidor. */
    static void scenario6_groups() {
        title("Cenário 6 — Grupos: uma mensagem num grupo com membros espalhados por 50 servidores");
        System.out.printf("  %10s %26s %26s %22s%n", "membros", "pub/sub por membro", "pub/sub por servidor", "cópias se 1 por membro");
        for (int g : new int[]{10, 100, 1_000, 10_000}) {
            long[] r = new long[2];
            for (int mode = 0; mode < 2; mode++) {
                Sim sim = new Sim(31);
                ChatSystem chat = new ChatSystem(sim, 50);
                chat.fanoutPerServer = mode == 1;
                List<String> users = new ArrayList<>();
                for (int i = 0; i < g; i++) users.add("m" + i);
                chat.conversation("grupo", users);
                for (int i = 0; i < g; i++) chat.connect("m" + i, sim.rng.nextInt(50));
                chat.send("m0", "grupo", "oi, grupo");
                r[mode] = chat.interServer;
            }
            System.out.printf("  %10s %26s %26s %22s%n", fmt(g), fmt(r[0]), fmt(r[1]), fmt(g - 1));
        }
        System.out.println("  » Por servidor, o custo entre servidores para de crescer em 49: cada servidor entrega localmente aos seus membros.");
        System.out.println("  » A mensagem é gravada UMA vez por conversa; cada membro só guarda até onde leu (a sequência), não uma cópia.");
    }

    /** Presença: quantas atualizações cada estratégia manda. */
    static void scenario7_presence() {
        title("Cenário 7 — Presença: 10 mil usuários, 100 contatos cada, 1 hora de conexões que piscam");
        List<Presence.Result> rs = Presence.simulate(10_000, 100, 0.1, 30, 5, 41);
        System.out.printf("  %-44s %14s %14s %34s%n", "", "atualizações", "por usuário/h", "piscadas anunciadas como offline");
        for (Presence.Result r : rs) {
            System.out.printf("  %-44s %14s %14.0f %34s%n", r.name(), fmt(r.messages()), r.perUserHour(), r.name().startsWith("A") || r.name().startsWith("B") ? "todas" : fmt(r.falseOffline()) + " (as que passam de 30 s)");
        }
        System.out.printf("  redução de A para D: %.0f×%n", (double) rs.get(0).messages() / rs.get(3).messages());
        double[] d = Presence.detectionDelays(10_000, 30, 90, 42);
        System.out.printf("  celular some sem fechar a conexão (heartbeat a cada 30 s, timeout de 90 s): notado entre %.0f e %.0f s, mediana %.0f s%n",
                d[0], d[d.length - 1], d[d.length / 2]);
        System.out.println("  » 10% dos usuários com a lista aberta recebem só 10% das atualizações; a carência some com as piscadas curtas.");
        System.out.println("  » O preço: quem sai de verdade aparece online por mais 30 s. Presença é aproximada por natureza.");
    }

    /** Um servidor com 50 mil conexões cai: todos reconectam no resto do cluster. */
    static void scenario8_reconnectStorm() {
        title("Cenário 8 — Um servidor cai com 50 mil conexões; o resto do cluster aceita 5 mil reconexões/s");
        System.out.printf("  %-40s %12s %12s %12s %10s %10s%n", "política do cliente", "tentativas", "recusadas", "pico/s", "99% em", "100% em");
        for (Reconnect.Policy p : Reconnect.Policy.values()) {
            Reconnect.Result r = Reconnect.run(50_000, 5_000, p, 51);
            String label = switch (p) {
                case FIXED_1S -> "tenta de novo a cada 1 s";
                case EXPONENTIAL -> "exponencial 1, 2, 4, 8 s… (sem jitter)";
                case EXPONENTIAL_FULL_JITTER -> "exponencial com jitter total";
            };
            System.out.printf("  %-40s %12s %12s %12s %10s %10s%n", label, fmt(r.attempts()), fmt(r.rejected()), fmt((long) r.peakPerS()), secs(r.p99s()), secs(r.allS()));
        }
        System.out.println("  » Sem jitter, as 50 mil tentativas chegam juntas a cada onda: o cluster recusa quase todas e gasta CPU com handshakes.");
        System.out.println("  » Com jitter total (o mesmo do exemplo 08), as tentativas se espalham e a capacidade é usada sem ondas.");
    }

    // ---------- helpers ----------

    static void setupPairs(ChatSystem chat, Sim sim, int users, int servers) {
        for (int a = 0; a < users / 2; a++) chat.conversation("dm-" + a, List.of("u" + (2 * a), "u" + (2 * a + 1)));
        for (int u = 0; u < users; u++) chat.connect("u" + u, sim.rng.nextInt(servers));
    }

    static String secs(double s) {
        return s < 0 ? "> 10.000 s" : String.format("%.1f s", s);
    }

    static String fmt(double v) {
        return String.format("%,.0f", v);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
