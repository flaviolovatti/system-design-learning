package systemdesign.resilience.autoscaling;

import static systemdesign.common.Console.title;

import java.util.List;
import java.util.Locale;

/**
 * Demo de autoscaling em 10 cenários. Acompanhe junto com docs/resilience/70-autoscaling.html.
 * Premissas do modelo em {@link Fleet}: 100 req/s por instância, boot de 3 min + aquecimento de 2 min a 50%,
 * decisão a cada minuto, fora do SLO acima de 85% de utilização.
 */
public class AutoscalingDemo {

    static final long SEED = 7;
    static final int DAY2 = 1440, END = Load.MINUTES;
    static final int SPK = Load.SPIKE_START, SPK_END = Load.SPIKE_START + Load.SPIKE_LEN;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_cycle();
        scenario2_delay();
        scenario3_cpuSaturates();
        scenario4_flapping();
        scenario5_compare();
        scenario5b_predictable();
        scenario6_drain();
        scenario7_maxAndShedding();
        scenario8_retries();
        scenario9_database();
    }

    // ---------- helpers ----------

    static Fleet run(double[] d, Fleet.Policy p, int bootMin, int warmMin) {
        Fleet f = new Fleet(d, 6);
        f.bootMin = bootMin;
        f.warmMin = warmMin;
        f.run(p, 0, END);
        return f;
    }

    /** Minutos fora do SLO e requisições perdidas numa janela [a, b). */
    static int outOfSlo(Fleet f, int a, int b) {
        int n = 0;
        for (int m = a; m < b; m++) if (f.cpuSeries[m] > 0.85 || f.servedSeries[m] + 1e-6 < f.demand[m]) n++;
        return n;
    }

    static double lost(Fleet f, int a, int b) {
        double s = 0;
        for (int m = a; m < b; m++) s += Math.max(0, f.demand[m] - f.servedSeries[m]) * 60;
        return s;
    }

    static double instanceHours(Fleet f, int a, int b) {
        double s = 0;
        for (int m = a; m < b; m++) s += f.fleetSize[m];
        return s / 60;
    }

    static String fmt(double v) {
        return String.format("%,.0f", v);
    }

    // ---------- cenários ----------

    static void scenario1_cycle() {
        title("Cenário 1 — O ciclo do dia e a capacidade fixa para o pico (dia 2, sem evento)");
        double[] d = Load.generate(SEED, 1);
        double peak = 0, trough = 1e9, sum = 0;
        int peakAt = 0, troughAt = 0;
        for (int m = DAY2; m < END; m++) {
            if (d[m] > peak) { peak = d[m]; peakAt = m; }
            if (d[m] < trough) { trough = d[m]; troughAt = m; }
            sum += d[m];
        }
        double avg = sum / 1440;
        int fixedN = (int) Math.ceil(peak / 60);
        System.out.printf("  demanda: mínimo %s req/s (%s), máximo %s req/s (%s), média %s req/s%n",
                fmt(trough), Load.clock(troughAt), fmt(peak), Load.clock(peakAt), fmt(avg));
        System.out.printf("  frota fixa para o pico com 60%% de CPU: %d instâncias = %s instâncias-hora no dia%n", fixedN, fmt(fixedN * 24.0));
        double ideal = 0;
        for (int m = DAY2; m < END; m++) ideal += Math.ceil(d[m] / 60) / 60.0;
        System.out.printf("  acompanhando a demanda perfeitamente (60%% sempre): %s instâncias-hora (%.0f%% da fixa)%n", fmt(ideal), 100 * ideal / (fixedN * 24.0));
        System.out.printf("  utilização média da frota fixa: %.0f%% (no vale das 04:00: %.0f%%)%n", 100 * avg / (fixedN * 100), 100 * trough / (fixedN * 100));
    }

    static void scenario2_delay() {
        title("Cenário 2 — O pico chega em 1 minuto; a instância nova, não (evento de 2,5× às 13:00 do dia 2)");
        double[] d = Load.generate(SEED, 2.5);
        System.out.printf("  demanda antes: %s req/s · durante o evento: %s req/s%n", fmt(d[SPK - 1]), fmt(d[SPK]));
        System.out.printf("  %-34s %12s %14s %18s%n", "tempo até a instância atender", "fora do SLO", "perdidas", "frota pronta em");
        int[][] cases = {{1, 1}, {3, 2}, {6, 4}, {0, 0}};
        String[] labels = {"contêiner: 1 min + 1 min aquecendo", "VM: 3 min + 2 min aquecendo", "VM grande: 6 min + 4 min aquecendo", "warm pool: já subida, entra na hora"};
        for (int i = 0; i < cases.length; i++) {
            Fleet f = run(d, Policies.arrivals(0.6, 10), cases[i][0], cases[i][1]);
            int readyAt = -1;
            int need = (int) Math.ceil(d[SPK] / 85);
            for (int m = SPK; m < SPK_END; m++) if (f.readySize[m] >= need) { readyAt = m - SPK; break; }
            System.out.printf("  %-34s %9d min %14s %15s%n", labels[i], outOfSlo(f, SPK, SPK_END), fmt(lost(f, SPK, SPK_END)),
                    readyAt < 0 ? "não chegou" : readyAt + " min");
        }
        System.out.println("  política: escalar pela demanda observada (60%), a mais rápida das reativas; o atraso é só do boot");
    }

    static void scenario3_cpuSaturates() {
        title("Cenário 3 — A CPU satura em 100%: target tracking passa do ponto ou sobe em degraus; a demanda/fila acerta de uma vez");
        double[] d = Load.generate(SEED, 2.5);
        for (Fleet.Policy p : List.of(Policies.targetTracking(0.6, 10), Policies.targetTrackingWarmup(0.6, 10), Policies.arrivals(0.6, 10))) {
            Fleet f = run(d, p, 3, 2);
            StringBuilder steps = new StringBuilder();
            int prev = f.fleetSize[SPK - 1];
            for (int m = SPK; m < SPK + 16; m++) {
                if (f.fleetSize[m] != prev) { steps.append(String.format(" +%dmin→%d", m - SPK, f.fleetSize[m])); prev = f.fleetSize[m]; }
            }
            System.out.printf("  %-31s frota %d →%s%n", p.name(), f.fleetSize[SPK - 1], steps);
            System.out.printf("  %-31s fora do SLO no evento: %d min · perdidas: %s · pico da frota: %d%n", "", outOfSlo(f, SPK, SPK_END), fmt(lost(f, SPK, SPK_END)), f.peakInstances);
        }
        System.out.println("  » Com a CPU em 100%, a conta só vê \"pelo menos 1,67× mais\". Contando as que ainda sobem, pede de novo a cada minuto");
        System.out.println("    e passa do ponto até o máximo; esperando o warmup, sobe em degraus de um boot cada. A demanda/fila sabe o tamanho do pico.");
        System.out.println("    (o target tracking sem warmup perdeu menos aqui porque entrou no evento com 21 instâncias em vez de 19 — e terminou com 60.)");
    }

    static void scenario4_flapping() {
        title("Cenário 4 — Oscilação: limiar único sem histerese nem cooldown × faixa com espera (dia 2, sem evento)");
        double[] d = Load.generate(SEED, 1);
        Fleet.Policy flappy = Policies.threshold(0.60, 0.60, 1, 1, 1, 0);
        Fleet.Policy calm = Policies.threshold(0.70, 0.40, 3, 10, 2, 5);
        System.out.printf("  %-34s %8s %12s %14s %16s%n", "", "ações", "remoções", "fora do SLO", "instâncias-hora");
        for (Fleet.Policy p : List.of(flappy, calm)) {
            Fleet f = run(d, p, 3, 2);
            int acts = 0, ins = 0;
            for (int m = DAY2 + 1; m < END; m++) {
                if (f.fleetSize[m] != f.fleetSize[m - 1]) acts++;
                if (f.fleetSize[m] < f.fleetSize[m - 1]) ins++;
            }
            System.out.printf("  %-34s %8d %12d %11d min %16s%n", p == flappy ? "sobe > 60%, desce < 60%, sem espera" : "sobe > 70% por 3 min, desce < 40% por 10", acts, ins, outOfSlo(f, DAY2, END), fmt(instanceHours(f, DAY2, END)));
        }
        System.out.println("  » Sem histerese, cada remoção empurra a CPU acima do limiar e a instância é pedida de volta: uma ação por minuto.");
        System.out.println("    Aqui o limiar fica longe dos 85%, então o SLO não sofre; o custo é a rotatividade (boots, conexões derrubadas no cenário 7).");
    }

    static void scenario5_compare() {
        title("Cenário 5 — Custo × SLO por política (dia 2, com o evento de 2,5× às 13:00)");
        double[] d = Load.generate(SEED, 2.5);
        double peakEvent = 0, peakNormal = 0;
        double[] normal = Load.generate(SEED, 1);
        for (int m = DAY2; m < END; m++) { peakEvent = Math.max(peakEvent, d[m]); peakNormal = Math.max(peakNormal, normal[m]); }
        List<Fleet.Policy> ps = List.of(Policies.fixed((int) Math.ceil(peakNormal / 60)), Policies.fixed((int) Math.ceil(peakEvent / 60)),
                Policies.threshold(0.70, 0.40, 3, 10, 2, 5), Policies.targetTracking(0.6, 10), Policies.targetTrackingWarmup(0.6, 10),
                Policies.arrivals(0.6, 10), Policies.predictive(0.6, 10));
        System.out.printf("  %-31s %16s %14s %14s %8s%n", "política", "instâncias-hora", "fora do SLO", "perdidas", "ações");
        for (Fleet.Policy p : ps) {
            Fleet f = run(d, p, 3, 2);
            int acts = 0;
            for (int m = DAY2 + 1; m < END; m++) if (f.fleetSize[m] != f.fleetSize[m - 1]) acts++;
            System.out.printf("  %-31s %16s %11d min %14s %8d%n", p.name(), fmt(instanceHours(f, DAY2, END)), outOfSlo(f, DAY2, END), fmt(lost(f, DAY2, END)), acts);
        }
        System.out.println("  » Num ciclo suave, o preditivo não ganha nada do reativo: a demanda sobe devagar perto do boot de 5 min.");
        System.out.println("    E ele não viu o evento, que não existia ontem: quem o cobre é o piso reativo.");
    }

    static void scenario5b_predictable() {
        title("Cenário 6 — Onde o preditivo ganha: todo dia às 09:00 a demanda dobra em 5 minutos (dia 2)");
        double[] d = Load.generate(SEED, 1, 2.0);
        int a = DAY2 + 9 * 60, b = a + 60;
        System.out.printf("  demanda às 08:59: %s req/s · às 09:05: %s req/s%n", fmt(d[a - 1]), fmt(d[a + 5]));
        System.out.printf("  %-31s %14s %14s %16s%n", "política", "fora do SLO", "perdidas", "instâncias-hora");
        for (Fleet.Policy p : List.of(Policies.arrivals(0.6, 10), Policies.predictive(0.6, 10))) {
            Fleet f = run(d, p, 3, 2);
            System.out.printf("  %-31s %11d min %14s %16s%n", p.name(), outOfSlo(f, a, b), fmt(lost(f, a, b)), fmt(instanceHours(f, DAY2, END)));
        }
        System.out.println("  (janela das 09:00 às 10:00; instâncias-hora do dia todo)");
        System.out.println("  » O preditivo pede a frota às 08:55, olhando o que aconteceu ontem às 09:00; o reativo só reage quando a rampa já começou.");
    }

    static void scenario6_drain() {
        title("Cenário 7 — Scale-in: desligar na hora × desregistrar e drenar (target tracking, dia 2)");
        double[] d = Load.generate(SEED, 1);
        for (boolean drain : new boolean[]{false, true}) {
            Fleet f = new Fleet(d, 6);
            f.drain = drain;
            f.run(Policies.targetTracking(0.6, 10), 0, END);
            System.out.printf("  %-30s %d remoções · requisições em voo perdidas: %s%n", drain ? "drena antes de desligar" : "desliga na hora", f.scaleIns, fmt(f.lostOnScaleIn));
        }
        System.out.println("  premissa: ~2 s de requisições em andamento por instância no momento da remoção (exemplo 46: desregistrar, esperar, desligar)");
    }

    static void scenario7_maxAndShedding() {
        title("Cenário 8 — Bateu no máximo (25 instâncias) durante o evento: fila sem limite × load shedding");
        double[] d = Load.generate(SEED, 2.5);
        for (boolean shed : new boolean[]{false, true}) {
            Fleet f = new Fleet(d, 6);
            f.max = 25;
            f.shed = shed;
            f.run(Policies.arrivals(0.6, 10), 0, END);
            int recovered = -1;
            if (!shed) {
                Fleet g = new Fleet(d, 6); g.max = 25; g.shed = false;
                for (int m = 0; m < END; m++) {
                    g.run(Policies.arrivals(0.6, 10), m, m + 1);
                    if (m > SPK_END && g.backlog < 1 && recovered < 0) recovered = m - SPK_END;
                }
            }
            if (shed) System.out.printf("  load shedding: recusa o excesso na hora · %s recusadas · quem é atendido tem latência normal%n", fmt(f.dropped));
            else System.out.printf("  fila sem limite: latência máxima %.0f s · %s requisições atendidas depois do timeout de 2 s · fila zera %d min depois do evento%n",
                    f.maxLatencyS, fmt(f.latePerMinute), recovered);
        }
        System.out.println("  » No teto, escalar não resolve mais: ou recusa rápido (exemplo 32), ou a fila faz todo mundo esperar além do timeout.");
    }

    static void scenario8_retries() {
        title("Cenário 9 — Retentativas no teto: cada falha original volta como 3 tentativas (máximo de 25 instâncias)");
        double[] d = Load.generate(SEED, 2.5);
        for (double rf : new double[]{0, 3}) {
            Fleet f = new Fleet(d, 6);
            f.max = 25;
            f.retryFactor = rf;
            f.run(Policies.arrivals(0.6, 10), 0, END);
            double peakArr = 0;
            int overEnd = SPK_END;
            for (int m = SPK; m < END; m++) if (f.servedSeries[m] + 1e-6 < f.demand[m] || f.cpuSeries[m] >= 1) overEnd = m;
            System.out.printf("  %-26s %s recusadas · sobrecarga até %d min depois do fim do evento%n", rf == 0 ? "sem retentativa" : "3 retentativas por falha", fmt(f.dropped), Math.max(0, overEnd - SPK_END + 1));
        }
        System.out.println("  » As retentativas somam carga justamente no teto: o excesso multiplica e a sobrecarga dura mais.");
        System.out.println("    Backoff com jitter e orçamento de retentativas (exemplo 08) limitam esse multiplicador.");
    }

    static void scenario9_database() {
        title("Cenário 10 — A aplicação escala; o banco, não");
        double[] d = Load.generate(SEED, 2.5);
        Fleet f = run(d, Policies.arrivals(0.6, 10), 3, 2);
        int pool = 10, dbMax = 200;
        System.out.printf("  pico da frota: %d instâncias × pool de %d = %d conexões no banco (limite configurado: %d)%n", f.peakInstances, pool, f.peakInstances * pool, dbMax);
        System.out.printf("  pool que caberia: %d por instância — ou um pooler na frente do banco (exemplo 69)%n", dbMax / f.peakInstances);
        System.out.println("  » Escalar leitura do banco: réplicas (exemplo 27). Escrita: sharding (exemplo 29). Nenhum dos dois em 5 minutos.");
    }
}
