package systemdesign.storage.backup;

import static systemdesign.common.Console.title;

import systemdesign.storage.backup.History.Op;
import systemdesign.storage.backup.RecoveryModel.Disaster;
import systemdesign.storage.backup.Restorer.Policy;
import systemdesign.storage.backup.Restorer.Result;
import systemdesign.storage.backup.Restorer.Where;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Demo de backup e recuperação de desastres em 8 cenários.
 * Acompanhe a saída junto com docs/storage/66-backup-disaster-recovery.html.
 *
 * RPO (Recovery Point Objective): quanto dado se perde, medido aqui em escritas legítimas que
 * não voltam. RTO (Recovery Time Objective): quanto tempo o sistema fica fora, calculado com o
 * {@link RecoveryModel} (premissas declaradas).
 */
public class BackupDemo {

    /** O desastre acontece no dia 6, às 14:00. */
    static final long T = 6 * History.DAY + 14 * History.HOUR;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        History base = History.generate(T + History.HOUR, 66);
        scenario1_replicaIsNotBackup(base);
        scenario2_pitr(base);
        scenario3_matrix(base);
        scenario4_silentCorruption();
        scenario5_sizeVsRto();
        scenario6_untestedBackups();
        scenario7_crossServiceConsistency();
        scenario8_drTiers();
    }

    /** O DELETE errado chega à réplica em meio segundo. */
    static void scenario1_replicaIsNotBackup(History base) {
        title("Cenário 1 — Réplica não é backup: DELETE sem WHERE às 14:00 do dia 6");
        History h = History.withBadOp(base, T, Op.DELETE_ALL);
        int before = h.stateAt(T - 1).size();
        System.out.printf("  primário antes do DELETE: %s pedidos%n", fmt(before));
        System.out.printf("  primário 1 s depois:      %s pedidos%n", fmt(h.stateAt(T + 1).size()));
        for (long lag : new long[]{0, 1, 5, 3_600}) {
            int rows = h.stateAt(T + 1 - lag).size();
            String label = lag == 3_600 ? "réplica atrasada de propósito (1 h)" : "réplica assíncrona, atraso de " + lag + " s";
            System.out.printf("  %-38s → %s pedidos 1 s depois%n", label, fmt(rows));
        }
        System.out.println("  » A réplica copia o erro tão rápido quanto copia os acertos: protege contra disco quebrado, não contra o DELETE.");
        System.out.println("  » Uma réplica atrasada de propósito dá uma janela para reagir, mas só se alguém perceber dentro dela.");
    }

    /** As estratégias diante do DELETE errado, notado 15 min depois. */
    static void scenario2_pitr(History base) {
        title("Cenário 2 — Voltar no tempo: o DELETE das 14:00 é notado às 14:15");
        History h = History.withBadOp(base, T, Op.DELETE_ALL);
        long noticed = T + 900;
        Map<Integer, String> truth = h.truthAt(noticed);
        System.out.printf("  %-44s %-26s %16s %18s%n", "estratégia", "restaurado até", "escritas perdidas", "linhas erradas");
        Policy daily = new Policy("diário", false, Where.OTHER_REGION, null, 60, 30);
        Policy pitr = new Policy("pitr", false, Where.OTHER_REGION, Where.OTHER_REGION, 60, 30);
        Result r1 = new Restorer(h, daily, 0, 6).restore(noticed, T - 1, List.of());
        line("cópia completa diária (00:00)", r1, h, noticed, truth);
        Result r2 = new Restorer(h, pitr, 0, 6).restore(noticed, T - 1, List.of());
        line("diária + WAL contínuo, PITR até 13:59:59", r2, h, noticed, truth);
        Map<Integer, String> replay = new HashMap<>(r2.state());
        for (History.Rec r : h.wal) {
            if (r.t() <= r2.restoredUntil() || r.t() > noticed) continue;
            if (!r.bad()) History.apply(replay, r);
        }
        System.out.printf("  %-44s %-26s %16s %18s%n", "PITR + reaplicar o WAL pulando o DELETE", "dia 6 14:15:00", "0", fmt(History.diff(replay, truth)));
        long fullRows = 0, incrRows = 0;
        Restorer copies = new Restorer(h, daily, 0, 6);
        Map<Integer, String> prev = null;
        for (Restorer.Snapshot s : copies.snapshots) {
            fullRows += s.state().size();
            incrRows += prev == null ? s.state().size() : History.diff(s.state(), prev);
            prev = s.state();
        }
        long walRecs = h.wal.stream().filter(r -> r.t() > 0 && r.t() <= 6 * History.DAY).count();
        System.out.printf("  armazenamento de 7 dias: completas diárias %s linhas · semanal + incrementais %s linhas · WAL %s registros%n",
                fmt(fullRows), fmt(incrRows), fmt(walRecs));
        System.out.println("  » A cópia diária devolve a tabela, mas sem as 14 h do dia. O PITR volta a 1 s antes do erro.");
        System.out.println("  » Restaurar até antes do DELETE perde os 15 min seguintes; reaplicar o log pulando só o DELETE perde nada.");
        System.out.println("    (Isso funciona aqui porque as escritas depois do erro não dependiam das linhas apagadas.)");
    }

    /** Quatro estratégias × quatro desastres: o que se perde e quanto tempo leva. */
    static void scenario3_matrix(History base) {
        title("Cenário 3 — Quatro estratégias × quatro desastres (dia 6, por volta das 14:00)");
        Policy[] ps = {
                new Policy("só réplica na mesma região", true, null, null, 60, 0),
                new Policy("diário no bucket da própria região", false, Where.SAME_REGION, null, 60, 7),
                new Policy("diário copiado para outra região", false, Where.OTHER_REGION, null, 60, 7),
                new Policy("diário + WAL, outra região, imutável", true, Where.IMMUTABLE, Where.IMMUTABLE, 60, 14)};
        for (Disaster d : Disaster.values()) {
            History h = d == Disaster.BAD_DELETE || d == Disaster.RANSOMWARE ? History.withBadOp(base, T, Op.DELETE_ALL) : base;
            System.out.printf("  %s%n", d.label);
            for (Policy p : ps) {
                String cell = cell(d, p, h);
                System.out.printf("    %-38s %s%n", p.name(), cell);
            }
        }
        System.out.println("  RTO = tempo até perceber + copiar 1 TB + reaplicar o log (premissas no RecoveryModel)");
        System.out.println("  » Cada desastre derruba uma estratégia diferente. Só a última sobrevive aos quatro, e é a mais cara.");
    }

    static String cell(Disaster d, Policy p, History h) {
        // o disco e a região caem no meio de um segmento de WAL (14:00:37); o DELETE e o ransomware começam às 14:00:00
        long at = d == Disaster.DISK || d == Disaster.REGION ? T + 37 : T;
        // até quando o WAL continua sendo arquivado: no DELETE o banco segue no ar até alguém perceber; nos outros, para no desastre
        long archiveStop = d == Disaster.BAD_DELETE ? T + (long) d.detectS : at;
        if (p.replica() && d == Disaster.DISK) {
            long lost = h.legitWritesIn(at - 1, at);
            return String.format("promove a réplica · perde %s (≤ 1 s) · RTO %s", writes(lost), RecoveryModel.hm(d.detectS + RecoveryModel.FAILOVER_S));
        }
        if (!p.hasFull()) return "SEM RECUPERAÇÃO: " + (d == Disaster.BAD_DELETE ? "a réplica copiou o DELETE" : d == Disaster.REGION ? "a réplica estava na mesma região" : "a réplica foi cifrada junto");
        List<Where> lost = switch (d) {
            case DISK, BAD_DELETE -> List.of();
            case REGION -> List.of(Where.SAME_REGION);
            case RANSOMWARE -> List.of(Where.SAME_REGION, Where.OTHER_REGION);   // a mesma credencial apaga os dois
        };
        long target = d == Disaster.BAD_DELETE || d == Disaster.RANSOMWARE ? at - 1 : at;
        Result r = new Restorer(h, p, 0, 6).restore(archiveStop, target, lost);
        if (!r.ok()) return "SEM RECUPERAÇÃO: " + (d == Disaster.RANSOMWARE ? "o atacante apagou as cópias que a credencial alcança" : "as cópias estavam na região que caiu");
        long w = h.legitWritesIn(r.restoredUntil(), at);
        long window = at - r.restoredUntil();
        boolean remote = p.fullWhere() != Where.SAME_REGION || d == Disaster.REGION;
        double rto = d.detectS + RecoveryModel.restoreSeconds(remote, p.hasWal() ? r.restoredUntil() % History.DAY : 0, RecoveryModel.DB_GB);
        return String.format("perde %s (%s) · RTO %s", writes(w), window < 120 ? window + " s" : RecoveryModel.hm(window), RecoveryModel.hm(rto));
    }

    static String writes(long n) {
        return fmt(n) + (n == 1 ? " escrita" : " escritas");
    }

    /** Um bug corrompe 2% das atualizações a partir do dia 2; alguém percebe no dia 7. */
    static void scenario4_silentCorruption() {
        title("Cenário 4 — Corrupção silenciosa: um bug grava valores errados desde o dia 2; notado no dia 7 às 10:00");
        long start = 2 * History.DAY, noticed = 7 * History.DAY + 10 * History.HOUR;
        History clean = History.generate(noticed, 4);
        History h = new History(0);
        Random rnd = new Random(44);
        for (History.Rec r : clean.wal) {
            String v = r.value();
            if (r.op() == Op.PUT && r.t() > start && rnd.nextInt(100) < 2) v = v + "#ERRO";
            h.append(r.t(), r.op(), r.id(), v, false);
        }
        Map<Integer, String> now = h.stateAt(noticed);
        Set<Integer> bad = new HashSet<>();
        now.forEach((k, v) -> { if (v.endsWith("#ERRO")) bad.add(k); });
        System.out.printf("  pedidos hoje: %s · com valor corrompido: %s%n", fmt(now.size()), fmt(bad.size()));
        Restorer copies = new Restorer(h, new Policy("diário", false, Where.OTHER_REGION, null, 60, 30), 0, 7);
        System.out.printf("  %-14s %-22s %-24s %22s %26s%n", "retenção", "cópia mais antiga", "cópia limpa mais nova", "voltar tudo perde", "conserto pontual");
        for (int keep : new int[]{3, 5, 7, 30}) {
            long oldest = noticed - keep * History.DAY;
            Restorer.Snapshot first = copies.snapshots.stream().filter(s -> s.t() >= oldest).findFirst().orElseThrow();
            Restorer.Snapshot cleanCopy = copies.snapshots.stream().filter(s -> s.t() >= oldest && s.t() <= start)
                    .reduce((a, b) -> b).orElse(null);
            String rollback = cleanCopy == null ? "—" : writes(h.legitWritesIn(cleanCopy.t(), noticed));
            String repair;
            if (cleanCopy == null) repair = "sem cópia limpa";
            else {
                long fixable = bad.stream().filter(cleanCopy.state()::containsKey).count();
                repair = fmt(fixable) + " voltam, " + fmt(bad.size() - fixable) + " à mão";
            }
            System.out.printf("  %-14s %-22s %-24s %22s %26s%n", keep + " dias", History.clock(first.t()),
                    cleanCopy == null ? "NENHUMA" : History.clock(cleanCopy.t()), rollback, repair);
        }
        System.out.println("  conserto pontual = só os pedidos corrompidos voltam ao valor da cópia limpa; os criados depois dela não têm cópia");
        System.out.println("  » Com 3 ou 5 dias de retenção, toda cópia já carrega o erro. A retenção precisa ser maior que o tempo até perceber.");
        System.out.println("  » E voltar tudo para o dia 2 apagaria 5 dias de pedidos bons: a cópia antiga serve para consertar, não para substituir.");
    }

    /** O RTO cresce com o tamanho: copiar 10 TB leva horas. */
    static void scenario5_sizeVsRto() {
        title("Cenário 5 — Tamanho × tempo de restauração (modelo: 250 MB/s por fluxo, WAL de 5% do banco por dia a 100 MB/s)");
        System.out.printf("  %-8s %18s %22s %22s %20s%n", "banco", "copiar (1 fluxo)", "+ 24 h de WAL", "+ 7 dias de WAL", "copiar (8 fluxos)");
        for (double gb : new double[]{100, 1_000, 10_000, 50_000}) {
            double copy = RecoveryModel.restoreSeconds(false, 0, gb);
            double day = RecoveryModel.restoreSeconds(false, History.DAY, gb);
            double week = RecoveryModel.restoreSeconds(false, 7 * History.DAY, gb);
            System.out.printf("  %-8s %18s %22s %22s %20s%n", gb >= 1_000 ? (int) (gb / 1_000) + " TB" : (int) gb + " GB",
                    RecoveryModel.hm(copy), RecoveryModel.hm(day), RecoveryModel.hm(week), RecoveryModel.hm(copy / 8));
        }
        System.out.println("  » Num banco grande, o RTO é dominado pela cópia: 10 TB num fluxo só passam de 11 h.");
        System.out.println("  » Cópias completas mais frequentes encurtam o log a reaplicar; paralelismo e snapshots de volume encurtam a cópia.");
    }

    /** O job de backup quebra em silêncio. Testar a restauração é o único jeito de saber. */
    static void scenario6_untestedBackups() {
        title("Cenário 6 — O backup que ninguém testou (20 mil anos simulados, retenção de 14 dias)");
        System.out.println("  premissa: 2 vezes por ano, uma mudança quebra o backup em silêncio (o job diz \"ok\", o arquivo não restaura)");
        System.out.printf("  %-28s %24s %26s %24s%n", "teste de restauração", "desastre com a última ruim", "sem nenhuma cópia boa", "dias extras perdidos*");
        for (int every : new int[]{0, 30, 7, 1}) {
            Random rnd = new Random(6);
            int years = 20_000, latestBad = 0, none = 0;
            long extraDays = 0;
            for (int y = 0; y < years; y++) {
                boolean[] good = new boolean[365];
                boolean broken = false;
                for (int d = 0; d < 365; d++) {
                    if (!broken && rnd.nextDouble() < 2.0 / 365) broken = true;
                    good[d] = !broken;
                    if (every > 0 && broken && d % every == every - 1) broken = false;   // o teste acha e alguém conserta
                }
                int disaster = 30 + rnd.nextInt(335);
                int last = disaster - 1;
                if (!good[last]) latestBad++;
                int found = -1;
                for (int d = last; d >= disaster - 14; d--) if (good[d]) { found = d; break; }
                if (found < 0) none++;
                else extraDays += last - found;
            }
            String label = every == 0 ? "nunca" : every == 1 ? "todo dia (automático)" : "a cada " + every + " dias";
            System.out.printf("  %-28s %23.1f%% %25.1f%% %24.2f%n", label, 100.0 * latestBad / years, 100.0 * none / years, (double) extraDays / (years - none));
        }
        System.out.println("  * além do dia normal, média entre os desastres que acharam uma cópia boa");
        System.out.println("  » Sem teste, a quebra só é descoberta no dia do desastre, e às vezes já passou da retenção.");
        System.out.println("  » Um teste diário automático (restaurar numa máquina descartável e conferir) limita o estrago a 1 dia.");
    }

    /** Dois bancos com backups em horários diferentes não combinam entre si. */
    static void scenario7_crossServiceConsistency() {
        title("Cenário 7 — Dois serviços, dois backups: pedidos às 00:00, pagamentos às 00:20");
        Random rnd = new Random(7);
        long[] orderAt = new long[6_000];          // pedido i criado em orderAt[i] (segundos desde 23:00, até 00:40)
        for (int i = 0; i < orderAt.length; i++) orderAt[i] = i;
        java.util.List<Pay> pays = new java.util.ArrayList<>();
        for (long t = 600; t < 6_000; t++) {        // cada segundo, um pagamento de um pedido de até 10 min atrás
            pays.add(new Pay(t, (int) (t - rnd.nextInt(600))));
        }
        long midnight = 3_600;
        System.out.printf("  %-46s %20s%n", "como restaurar", "pagamentos órfãos");
        System.out.printf("  %-46s %20s%n", "cada um da sua cópia (00:00 e 00:20)", fmt(orphans(pays, orderAt, midnight, midnight + 1_200)));
        System.out.printf("  %-46s %20s%n", "os dois por PITR até 00:00", fmt(orphans(pays, orderAt, midnight, midnight)));
        System.out.printf("  %-46s %20s%n", "PITR até 00:00, pagamentos sem NTP (1 min atrás)", fmt(orphans(pays, orderAt, midnight, midnight + 60)));
        System.out.println("  órfão = pagamento de um pedido que não existe no banco de pedidos restaurado");
        System.out.println("  » Cada backup é consistente sozinho; juntos, contam histórias diferentes. Restaurar todos até o mesmo instante resolve");
        System.out.println("    quase tudo, e o que sobra (relógios, eventos em voo) pede reconciliação, como no exemplo 41.");
    }

    record Pay(long t, int order) {
    }

    /** Pagamentos restaurados (até {@code paysUntil}) cujo pedido não foi restaurado (criado depois de {@code ordersUntil}). */
    static int orphans(List<Pay> pays, long[] orderAt, long ordersUntil, long paysUntil) {
        int n = 0;
        for (Pay p : pays) if (p.t() <= paysUntil && orderAt[p.order()] > ordersUntil) n++;
        return n;
    }

    /** Quanto custa reduzir o RTO e o RPO (modelo com premissas). */
    static void scenario8_drTiers() {
        title("Cenário 8 — Níveis de recuperação de desastres (modelo: banco de 1 TB, custos relativos à produção)");
        double detect = Disaster.REGION.detectS;
        double cold = detect + 2 * History.HOUR + RecoveryModel.restoreSeconds(true, History.DAY / 2.0, RecoveryModel.DB_GB);
        double pilot = detect + 30 * 60;
        double warm = detect + 5 * 60;
        System.out.printf("  %-22s %14s %18s %18s%n", "nível", "custo extra", "RPO", "RTO");
        System.out.printf("  %-22s %14s %18s %18s%n", "backup frio", "+5%", "até 24 h", RecoveryModel.hm(cold));
        System.out.printf("  %-22s %14s %18s %18s%n", "pilot light", "+15%", "≤ 1 min (WAL)", RecoveryModel.hm(pilot));
        System.out.printf("  %-22s %14s %18s %18s%n", "warm standby", "+50%", "segundos", RecoveryModel.hm(warm));
        System.out.printf("  %-22s %14s %18s %18s%n", "ativo-ativo", "+100%", "~0 (exemplo 62)", RecoveryModel.hm(60));
        System.out.println("  custos são premissas (proporção do custo de produção), não preços medidos");
        System.out.println("  backup frio: subir a infraestrutura (2 h) + copiar 1 TB de outra região + 12 h de WAL em média");
        System.out.println("  pilot light: banco replicando na outra região, o resto da aplicação desligado e subindo em 30 min");
        System.out.println("  » Cada degrau corta horas de RTO e custa mais. A escolha vem de quanto custa cada hora fora do ar.");
    }

    // ---------- helpers ----------

    static void line(String name, Result r, History h, long noticed, Map<Integer, String> truth) {
        System.out.printf("  %-44s %-26s %16s %18s%n", name, History.clock(r.restoredUntil()), fmt(h.legitWritesIn(r.restoredUntil(), noticed)),
                fmt(History.diff(r.state(), truth)));
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
