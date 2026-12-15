package systemdesign.resilience.progressivedelivery;

import static systemdesign.common.Console.title;

import java.util.Locale;
import java.util.Random;

/**
 * Demo de canary, feature flags e deploy progressivo em 6 cenários.
 * Acompanhe a saída junto com docs/resilience/57-progressive-delivery.html.
 */
public class ProgressiveDeliveryDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_strategies();
        scenario2_baseline();
        scenario3_segments();
        scenario4_flags();
        scenario5_migration();
        scenario6_shadow();
    }

    /** O mesmo bug (0,5% → 3% de erro) entregue de quatro jeitos. */
    static void scenario1_strategies() {
        title("Cenário 1 — Raio de impacto: o mesmo bug (erro de 0,5% para 3%) em 4 estratégias");
        System.out.println("  1.000 req/s, 200 mil usuários, frota de 20 instâncias; monitor confere a cada 60 s");
        System.out.printf("  %-34s %9s %12s %14s %16s %16s%n", "", "detectou", "rollback ok", "erros do bug", "usuários c/ erro", "usuários expostos");
        for (Rollout.Strategy s : Rollout.Strategy.values()) {
            Rollout r = new Rollout();
            r.strategy = s;
            r.detection = Rollout.Detection.CONCURRENT;   // vira histórico sozinho quando não há linha de base
            r.run();
            System.out.printf("  %-34s %8s %12s %14s %16s %16s%n", s.label, sec(r.detectedAt), sec(r.rollbackDoneAt),
                    fmt(r.bugErrors), fmt(r.affectedUsers), fmt(r.exposedUsers));
        }
        System.out.println("  » Big-bang e blue-green detectam rápido (100% do tráfego = muita amostra), mas todo mundo já está na versão ruim.");
        System.out.println("  » Blue-green volta em 10 s (a versão antiga continua de pé); big-bang precisa de um deploy novo (5 min).");
        System.out.println("  » O canary detecta com 1% do tráfego: o bug atinge uma fração dos usuários, e a volta é só mudar o roteamento.");
    }

    /** O que o canary consegue ver em cada etapa, e por que comparar com a linha de base e não com ontem. */
    static void scenario2_baseline() {
        title("Cenário 2 — O analisador: tamanho de amostra, linha de base e espiar o resultado");
        int trials = 300;
        System.out.println("  a) chance de detectar a piora numa etapa de 10 min (z > 3,09), " + trials + " deploys por linha:");
        System.out.printf("  %-24s %10s %10s %10s %18s%n", "piora", "1%", "5%", "25%", "amostra p/ 80%");
        for (double p1 : new double[]{0.008, 0.010, 0.030}) {
            StringBuilder row = new StringBuilder();
            for (double share : new double[]{0.01, 0.05, 0.25}) {
                row.append(String.format(" %9.0f%%", 100.0 * detectRate(share, 0.005, p1, 600, trials, Stats.Z_999, false, 11)));
            }
            System.out.printf("  0,5%% → %-17s%s %15s req%n", pct(p1), row, fmt(Math.round(Stats.sampleSize(0.005, p1, Stats.Z_999))));
        }
        System.out.println("     (a 1.000 req/s, 1% do tráfego são 10 req/s: 6.000 requisições em 10 min)");

        System.out.println();
        System.out.println("  b) deploys SEM bug (A/A) em 300 dias: a taxa de erro de cada dia varia (média 0,5%, desvio 0,1 pp)");
        System.out.println("     e em 10% dos dias uma dependência piora as duas versões por 3 min. Canary de 5%, 10 min:");
        long[] alarms = aaFalseAlarms(300, 21);
        System.out.printf("     comparando com a taxa de ONTEM (0,5%%): %d alarmes falsos (%.0f%% dos deploys)%n", alarms[0], alarms[0] / 3.0);
        System.out.printf("     comparando com a versão antiga AGORA:   %d alarmes falsos (%.0f%% dos deploys)%n", alarms[1], alarms[1] / 3.0);

        System.out.println();
        System.out.println("  c) espiar: deploys sem bug, limiar de 95% (z > 1,645), canary de 5% por 10 min, 1.000 deploys:");
        double once = detectRate(0.05, 0.005, 0.005, 600, 1_000, Stats.Z_95, false, 31);
        double peek = detectRate(0.05, 0.005, 0.005, 600, 1_000, Stats.Z_95, true, 31);
        System.out.printf("     um teste só, no fim: %.1f%% de alarmes falsos · testando a cada minuto: %.1f%%%n", 100 * once, 100 * peek);
        System.out.println("  » Erro pequeno com pouco tráfego não aparece: 0,5% → 0,8% precisa de ~9.500 requisições no canary (16 min a 1%).");
        System.out.println("  » A taxa de ontem não é a de hoje. A linha de base certa é a versão antiga rodando agora, com a mesma carga.");
        System.out.println("  » Olhar o resultado a cada minuto e parar no primeiro z alto multiplica os alarmes falsos: use um limiar mais rígido.");
    }

    /** Um bug que só existe no iOS (5% dos usuários). */
    static void scenario3_segments() {
        title("Cenário 3 — Bug só no iOS (5% dos usuários: erro de 0,5% para 6,5%), canary 1% → 5% → 25% → 100%");
        System.out.printf("  %-40s %10s %14s %16s%n", "análise", "detectou", "erros do bug", "usuários c/ erro");
        for (Rollout.Detection d : new Rollout.Detection[]{Rollout.Detection.CONCURRENT, Rollout.Detection.CONCURRENT_SEGMENTED}) {
            Rollout r = new Rollout();
            r.bugPlatform = 0;
            r.bugExtra = 0.06;
            r.detection = d;
            r.run();
            String label = d == Rollout.Detection.CONCURRENT ? "taxa total da versão nova" : "por plataforma (Bonferroni, 3 testes)";
            System.out.printf("  %-40s %9s %14s %16s   %s%n", label, sec(r.detectedAt), fmt(r.bugErrors), fmt(r.affectedUsers), r.reason);
        }
        System.out.println();
        System.out.println("  quem cai no canary de 5% (30 min, sem bug):");
        for (boolean byUser : new boolean[]{false, true}) {
            Rollout r = new Rollout();
            r.bugExtra = 0;
            r.detection = Rollout.Detection.NONE;
            r.canarySteps = new double[]{0.05};
            r.durationSec = 1_800;
            r.assignByUser = byUser;
            r.run();
            System.out.printf("  %-40s %s usuários viram a versão nova · %s viram as duas%n", byUser ? "por hash estável do usuário" : "sorteio a cada requisição",
                    fmt(r.exposedUsers), fmt(r.flickerUsers));
        }
        System.out.println("  » Um bug num segmento pequeno some na média. Quebrar a análise por segmento acha antes.");
        System.out.println("  » Sorteando por requisição, quase todo mundo vê as duas versões (a tela muda e volta). Com hash, cada um vê uma só.");
    }

    /** Separar deploy de release: o código vai desligado; ligar e desligar é configuração. */
    static void scenario4_flags() {
        title("Cenário 4 — Feature flag: o bug foi LIGADO para 100% às 12:00; o alarme toca em 60 s. Quanto até desligar?");
        Random rnd = new Random(41);
        double errsPerSec = 1_000 * 0.025;
        System.out.printf("  %-44s %16s %14s%n", "como desligar", "último servidor", "erros do bug");
        String[] labels = {"rollback do código (novo deploy, 5 min)", "flag com polling a cada 30 s", "flag com streaming (push, ~2 s)"};
        for (int mode = 0; mode < 3; mode++) {
            double errors = 0, last = 0;
            for (int inst = 0; inst < Rollout.INSTANCES; inst++) {
                double off = switch (mode) {
                    case 0 -> 60 + 300;
                    case 1 -> 60 + rnd.nextDouble() * 30;   // cada servidor busca a configuração na sua vez
                    default -> 60 + 1 + rnd.nextDouble() * 2;
                };
                errors += off * errsPerSec / Rollout.INSTANCES;
                last = Math.max(last, off);
            }
            System.out.printf("  %-44s %13.0f s %14s%n", labels[mode], last, fmt(Math.round(errors)));
        }
        System.out.println();
        System.out.println("  dívida de flags: cada flag ligada/desligada dobra as combinações que o código pode estar rodando");
        for (int n : new int[]{5, 10, 20, 30}) System.out.printf("    %2d flags ativas → %,d combinações%n", n, 1L << n);
        System.out.println("  » Com flag, desligar não depende de deploy; o que sobra é o minuto até o alarme e o atraso até a flag chegar a cada servidor.");
        System.out.println("  » Flag velha é código morto com um if no meio. Dê prazo de validade a cada flag de release e apague depois.");
    }

    /** Durante o canary as duas versões usam o mesmo banco; o rollback volta o código, não os dados. */
    static void scenario5_migration() {
        title("Cenário 5 — Migração de banco: trocar a coluna nome por nome_completo (10 mil clientes, canary de 10%)");
        System.out.printf("  %-34s %14s %18s %22s%n", "plano", "erros de SQL", "leituras velhas", "velhas após rollback");
        for (Migration.Plan p : Migration.Plan.values()) {
            Migration.Result r = Migration.run(p, 10_000, 20_000, 20_000, 0.10, 51);
            System.out.printf("  %-34s %14s %18s %22s%n", p.label, fmt(r.errors()), fmt(r.staleReads()), fmt(r.staleAfterRollback()));
        }
        System.out.println("  20 mil operações com canary (metade leituras) + 20 mil depois de voltar para a v1");
        System.out.println("  » Renomear quebra a v1, que ainda atende 90%. Usar só a coluna nova deixa cada versão vendo dados diferentes.");
        System.out.println("  » Expandir → migrar → contrair: a v2 grava nas duas e lê a antiga enquanto a v1 existir; ler a nova e remover a antiga são passos seguintes.");
    }

    /** Dark launch: mandar uma cópia do tráfego para a versão nova e jogar a resposta fora. */
    static void scenario6_shadow() {
        title("Cenário 6 — Tráfego sombra: 100 mil requisições espelhadas para a v2 (a resposta dela é descartada)");
        Random rnd = new Random(61);
        int n = 100_000, diffs = 0, sideEffects = 0;
        for (int i = 0; i < n; i++) {
            boolean coupon = rnd.nextDouble() < 0.015;                 // a v2 arredonda errado o desconto de cupom
            if (coupon) diffs++;
            if (rnd.nextDouble() < 0.20) sideEffects++;                 // 20% das requisições mandam e-mail ou cobram
        }
        System.out.printf("  respostas diferentes da v1: %s (%.1f%%) · usuários afetados: 0%n", fmt(diffs), 100.0 * diffs / n);
        System.out.printf("  carga: %s requisições viram %s (2×) · efeitos colaterais que seriam DUPLICADOS sem isolar: %s%n",
                fmt(n), fmt(2L * n), fmt(sideEffects));
        System.out.println("  » A sombra acha o bug antes de qualquer usuário ver, mas custa o dobro de carga e não pode ter efeitos:");
        System.out.println("    e-mails, cobranças e escritas da cópia precisam ir para stubs (ou um banco separado).");
    }

    // ---------- helpers ----------

    /**
     * Fração de deploys em que o analisador acusa a versão nova, numa etapa com {@code share} do tráfego.
     * A linha de base é grande (95% ou mais do tráfego) e é amostrada pela aproximação normal; o canary, exato.
     */
    static double detectRate(double share, double p0, double p1, int seconds, int trials, double z, boolean peekEveryMinute, long seed) {
        Random rnd = new Random(seed);
        int perMinCanary = (int) Math.round(Rollout.RPS * 60 * share), perMinBase = Rollout.RPS * 60 - perMinCanary;
        int detected = 0;
        for (int t = 0; t < trials; t++) {
            long e1 = 0, n1 = 0, e0 = 0, n0 = 0;
            boolean alarm = false;
            for (int m = 0; m < seconds / 60 && !alarm; m++) {
                for (int i = 0; i < perMinCanary; i++) if (rnd.nextDouble() < p1) e1++;
                n1 += perMinCanary;
                double mean = perMinBase * p0, sd = Math.sqrt(perMinBase * p0 * (1 - p0));
                e0 += Math.max(0, Math.round(mean + sd * rnd.nextGaussian()));
                n0 += perMinBase;
                if (peekEveryMinute && Stats.twoProportionZ(e1, n1, e0, n0) > z) alarm = true;
            }
            if (!peekEveryMinute && Stats.twoProportionZ(e1, n1, e0, n0) > z) alarm = true;
            if (alarm) detected++;
        }
        return (double) detected / trials;
    }

    /** Deploys sem bug: [alarmes comparando com ontem, alarmes comparando com a linha de base]. */
    static long[] aaFalseAlarms(int days, long seed) {
        Random rnd = new Random(seed);
        long hist = 0, conc = 0;
        int perMinCanary = Rollout.RPS * 60 / 20, perMinBase = Rollout.RPS * 60 - perMinCanary;
        for (int d = 0; d < days; d++) {
            double today = Math.max(0.002, 0.005 + 0.001 * rnd.nextGaussian());
            boolean incident = rnd.nextDouble() < 0.10;
            int incStart = rnd.nextInt(8);
            long e1 = 0, n1 = 0, e0 = 0, n0 = 0;
            long[] winE = new long[10];
            boolean hAlarm = false, cAlarm = false;
            for (int m = 0; m < 10; m++) {
                double p = today + (incident && m >= incStart && m < incStart + 3 ? 0.004 : 0);
                long em = 0;
                for (int i = 0; i < perMinCanary; i++) if (rnd.nextDouble() < p) em++;
                e1 += em;
                n1 += perMinCanary;
                winE[m] = em;
                double mean = perMinBase * p, sd = Math.sqrt(perMinBase * p * (1 - p));
                e0 += Math.max(0, Math.round(mean + sd * rnd.nextGaussian()));
                n0 += perMinBase;
                long we = 0;
                int from = Math.max(0, m - 4);
                for (int k = from; k <= m; k++) we += winE[k];
                if (Stats.oneProportionZ(we, (long) (m - from + 1) * perMinCanary, 0.005) > Stats.Z_999) hAlarm = true;
                if (Stats.twoProportionZ(e1, n1, e0, n0) > Stats.Z_999) cAlarm = true;
            }
            if (hAlarm) hist++;
            if (cAlarm) conc++;
        }
        return new long[]{hist, conc};
    }

    static String sec(int s) {
        if (s < 0) return "—";
        return s >= 60 ? String.format("%d min %02d s", s / 60, s % 60) : s + " s";
    }

    static String pct(double p) {
        return String.format("%.1f%%", 100 * p);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
