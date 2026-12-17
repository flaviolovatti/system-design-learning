package systemdesign.casestudies.gameserver;

import static systemdesign.common.Console.title;

import java.util.Locale;

/**
 * Exemplo 99 — servidor de jogo multiplayer.
 *
 * <p>Cinco cenários com rede simulada (atraso, jitter e perda sorteados com semente fixa): servidor autoritativo ×
 * lockstep, predição e reconciliação, interpolação × extrapolação, compensação de lag e o tamanho dos snapshots.
 * Nada depende do relógio da máquina; a saída é a mesma em toda execução.
 */
public final class GameServerDemo {

    static final long SEED = 99;

    public static void main(String[] args) {
        authoritativeVsLockstep();
        prediction();
        interpolation();
        lagCompensation();
        snapshots();
    }

    // ------------------------------------------------------------------ 1
    static void authoritativeVsLockstep() {
        title("1. Servidor autoritativo com tick fixo × lockstep peer-to-peer");
        System.out.println("Banda, com cabeçalho UDP/IP de 28 B + 8 B do protocolo, comando de 8 B e estado de 18 B por jogador");
        System.out.println("(snapshot completo, sem as otimizações do cenário 5):");
        System.out.printf("%-9s %-5s %16s %16s %16s %18s%n", "jogadores", "tick", "autor.: desce", "autor.: servidor", "lockstep: sobe", "cliente-autor.: sobe");
        for (int n : new int[] {8, 64})
            for (int hz : new int[] {20, 30, 60}) {
                double down = (36 + n * 18) * hz * 8 / 1000.0, up = (36 + 8) * hz * 8 / 1000.0;
                double server = n * (down + up) / 1000;
                double lock = (n - 1) * (36 + 8) * hz * 8 / 1000.0, ca = (n - 1) * (36 + 18) * hz * 8 / 1000.0;
                System.out.printf("%-9d %-5s %16s %16s %16s %18s%n", n, hz + " Hz", num(down, 1) + " kbit/s", num(server, 2) + " Mbit/s", num(lock, 1) + " kbit/s", num(ca, 1) + " kbit/s");
            }
        System.out.println();
        System.out.println("Lockstep com 8 peers a 30 Hz, 120 s: atraso de ida entre pares de 10–50 ms + 0–10 ms de jitter,");
        System.out.println("1% de pacotes com +80 ms e 1% de perda (o pacote seguinte traz o comando de novo).");
        System.out.printf("%-42s %14s %12s %16s%n", "cenário", "atraso médio", "p99", "ticks atrasados");
        double T = 1000.0 / 30;
        for (double bad : new double[] {0, 120})
            for (double d : bad == 0 ? new double[] {50, 100, 150} : new double[] {150, 250}) {
                Lockstep.Result r = Lockstep.run(Lockstep.bases(8, SEED, bad), T, d, 3600, 0.01, SEED + 1);
                String name = (bad == 0 ? "todos perto" : "um peer +120 ms") + ", atraso de entrada " + (int) d + " ms";
                System.out.printf("%-42s %14s %12s %16s%n", name, ms(r.feltMean()), ms(r.feltP99()), pct(r.lateTickPct()));
            }
        System.out.println("No lockstep, todo comando espera o atraso de entrada, e o peer mais lento trava todos.");
        System.out.println("No autoritativo, cada cliente só depende da própria rota até o servidor (cenário 2).");
        System.out.println();
        System.out.println("Speed hack: o cliente diz que andou a 12 m/s por 5 s (o máximo do jogo é 6 m/s).");
        double extra = (12 - 6) * 5;
        System.out.printf("  cliente-autoritativo (peers aceitam a posição): %s m a mais aceitos%n", num(extra, 0));
        System.out.println("  lockstep (todos simulam os comandos):           0 m — o comando 'andar' tem velocidade fixa na simulação");
        System.out.println("  servidor autoritativo:                          0 m — o servidor simula e limita");
        System.out.println("  Mas no lockstep cada peer tem o estado inteiro do jogo: um 'map hack' vê tudo, e não há como esconder.");
        System.out.println();
        Lockstep.Desync ds = Lockstep.desync(3600, 30);
        System.out.println("Dessincronização: dois peers com a mesma física (5 corpos com atração), um com a*b+c e o outro com fma:");
        System.out.printf("  primeiro bit diferente no tick %d; checksum a cada 30 ticks detecta no tick %d%n", ds.firstBitTick(), ds.detectedTick());
        System.out.printf("  diferença > 1 mm no tick %s; > 1 m no tick %s; após 60 s: %s m%n",
                ds.mmTick() < 0 ? "—" : String.valueOf(ds.mmTick()), ds.meterTick() < 0 ? "—" : String.valueOf(ds.meterTick()), num(ds.finalDiff(), 2));
    }

    // ------------------------------------------------------------------ 2
    static void prediction() {
        title("2. Predição no cliente e reconciliação");
        System.out.println("60 Hz, 120 s, comando muda em ~5% dos ticks, 6 m/s; snapshot do servidor a 20 Hz; ida 50 ms ± 15 ms.");
        Prediction.Result base = Prediction.run(50, 15, 0, 1, SEED);
        System.out.printf("Sem predição, do comando até aparecer na tela: média %s, p95 %s.%n", ms(base.latMean()), ms(base.latP95()));
        System.out.printf("Com predição: 1 quadro (%s), e o servidor corrige quando discorda.%n%n", ms(Prediction.T));
        System.out.printf("%-34s %16s %16s %16s%n", "rede", "correções/min", "correção média", "maior correção");
        Object[][] cases = {
            {"sem jitter, sem perda", 0.0, 0.0, 1},
            {"jitter ±15 ms, sem perda", 15.0, 0.0, 1},
            {"jitter ±25 ms, sem perda", 25.0, 0.0, 1},
            {"jitter ±15 ms, 1% de perda", 15.0, 0.01, 1},
            {"jitter ±15 ms, 5% de perda", 15.0, 0.05, 1},
            {"±25 ms, 5% + 3 últimos comandos", 25.0, 0.05, 3},
        };
        for (Object[] c : cases) {
            Prediction.Result r = Prediction.run(50, (double) c[1], (double) c[2], (int) c[3], SEED);
            System.out.printf("%-34s %16s %16s %16s%n", c[0], num(r.perMinute(), 1), num(r.corrMeanCm(), 1) + " cm", num(r.corrMaxCm(), 1) + " cm");
        }
        System.out.println("Com ±25 ms, a diferença entre dois pacotes seguidos passa do tick (16,7 ms): um chega antes do anterior,");
        System.out.println("o servidor aplica o mais novo e o atrasado vira 'parado'. Mandar os últimos comandos em todo pacote");
        System.out.println("resolve a perda e a troca de ordem.");
    }

    // ------------------------------------------------------------------ 3
    static void interpolation() {
        title("3. Jogador remoto: último snapshot × interpolação × extrapolação");
        System.out.println("Alvo a 5 m/s; snapshots a 20 Hz; ida 50 ms ± 15 ms; 2% de perda; tela a 60 Hz.");
        for (double[] mv : new double[][] {{300, 1200}, {150, 400}}) {
        Interpolation sim = new Interpolation(0.02, SEED, mv[0], mv[1]);
        System.out.printf("%n%s (muda de direção a cada %s–%s s)%n", mv[0] == 300 ? "andando" : "esquivando", num(mv[0] / 1000, 2), num(mv[1] / 1000, 2));
        System.out.printf("%-26s %12s %20s %16s %16s %14s%n", "como desenha", "atraso", "erro no instante", "erro vs agora", "quadros c/ salto", "buffer vazio");
        Object[][] m = {{"último snapshot", 0, 0.0}, {"interpolação 100 ms", 1, 100.0}, {"interpolação 50 ms", 1, 50.0}, {"extrapolação até agora", 2, 0.0}};
        for (Object[] c : m) {
            Interpolation.Result r = sim.run((int) c[1], (double) c[2]);
            System.out.printf("%-26s %12s %20s %16s %16s %14s%n", c[0], ms(r.ageMs()), num(r.errRepresented() * 100, 1) + " cm",
                    num(r.errNow() * 100, 1) + " cm", pct(r.jumpPct()), (int) c[1] == 1 ? pct(r.starvedPct()) : "—");
        }
        }
        System.out.println("'Erro no instante' compara com onde o alvo estava no instante que a tela representa; 'salto' é andar mais de 20 cm");
        System.out.println("entre dois quadros (andando, um quadro anda 8,3 cm).");
    }

    // ------------------------------------------------------------------ 4
    static void lagCompensation() {
        title("4. Compensação de lag: rewind das hitboxes no servidor");
        System.out.println("Alvo andando de lado a 5 m/s, trocando de sentido a cada 0,2–0,8 s; hitbox de 0,3 m de raio; mira perfeita");
        System.out.println("no que o atirador vê (ruído de 5 cm); interpolação de 100 ms; 20.000 tiros por linha; rewind limitado a 200 ms.");
        LagComp lc = new LagComp(SEED);
        System.out.printf("%-14s %18s %18s %26s%n", "RTT atirador", "sem compensação", "com compensação", "alvo já estava (RTT 40 ms)");
        for (double rtt : new double[] {20, 60, 120, 250}) {
            double off = lc.hitRate(rtt, false, 0, 20_000, SEED + 2), on = lc.hitRate(rtt, true, 200, 20_000, SEED + 2);
            double w = LagComp.behindWallMs(rtt, 40, 200);
            System.out.printf("%-14s %18s %18s %26s%n", ms(rtt), pct(off), pct(on), ms(w) + " · " + num(w / 1000 * LagComp.SPEED, 2) + " m adiante");
        }
        System.out.println("A última coluna é o 'morri atrás da parede': quanto tempo, na tela do alvo, entre onde ele foi atingido e quando");
        System.out.println("ele fica sabendo (rewind + RTT do próprio alvo), e quanto ele andou nesse tempo.");
        System.out.println();
        System.out.println("Vantagem de quem aparece na quina (os dois com RTT 40 ms, interpolação de 2 ticks):");
        for (double hz : new double[] {20, 64, 128})
            System.out.printf("  tick %-6s quem espera parado vê quem aparece %s depois%n", (int) hz + " Hz", ms(LagComp.peekerAdvantageMs(40, 40, hz, 2)));
        System.out.printf("  tick 64 Hz, RTT 150 ms dos dois:     %s%n", ms(LagComp.peekerAdvantageMs(150, 150, 64, 2)));
    }

    // ------------------------------------------------------------------ 5
    static void snapshots() {
        title("5. Escala: tamanho do snapshot por cliente");
        System.out.println("100 jogadores, 80% em 5 focos; 30 Hz por 60 s; metade anda a 5 m/s; raio de interesse 150 m; snapshot > 1.200 B fragmenta.");
        Snapshots s = new Snapshots(SEED);
        String[] names = {"completo, floats", "completo, quantizado", "delta do confirmado", "AOI 150 m, completo", "AOI + delta"};
        for (double loss : new double[] {0, 0.05}) {
            System.out.printf("%nperda %s%n", pct(loss));
            System.out.printf("%-22s %14s %14s %16s %16s %14s%n", "codificação", "bytes/tick", "por cliente", "servidor (100)", "entidades/tick", "> 1.200 B");
            for (int enc = 0; enc < 5; enc++) {
                if (loss > 0 && (enc == 0 || enc == 1 || enc == 3)) continue;
                Snapshots.Result r = s.run(enc, loss, SEED + 3);
                System.out.printf("%-22s %14s %14s %16s %16s %14s%n", names[enc], num(r.bytesPerTick(), 0), num(r.kbpsPerClient(), 1) + " kbit/s",
                        num(r.serverMbps(), 2) + " Mbit/s", num(r.entitiesSent(), 1), pct(r.overMtuPct()));
            }
        }
        System.out.println();
        System.out.println("Fora do loop da partida: matchmaking por região e ping escolhe o servidor; cada partida é um processo");
        System.out.println("isolado (vários por máquina), e o progresso vai para um serviço à parte, não para o loop de tick.");
    }

    static String pct(double x) { return String.format(Locale.ROOT, "%.1f%%", 100 * x).replace('.', ','); }

    static String num(double x, int d) { return String.format(Locale.ROOT, "%,." + d + "f", x).replace(',', '_').replace('.', ',').replace('_', '.'); }

    static String ms(double x) { return num(x, 1) + " ms"; }
}
