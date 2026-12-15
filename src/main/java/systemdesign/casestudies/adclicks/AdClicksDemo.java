package systemdesign.casestudies.adclicks;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Estudo de caso: agregação de cliques de anúncios, de ponta a ponta, em 8 cenários.
 * Todos usam a mesma carga sintética de 10 minutos (veja {@link Workload}).
 * Acompanhe a saída junto com docs/casestudies/75-ad-click-aggregation.html.
 */
public class AdClicksDemo {

    static final long SEED = 75;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        List<Click> all = Workload.generate(SEED);
        List<Click> unique = new ArrayList<>();             // sem cópias: a verdade de cobrança (bots à parte)
        for (Click c : all) if (!c.duplicate()) unique.add(c);
        List<Click> billable = new ArrayList<>();
        for (Click c : unique) if (!c.bot()) billable.add(c);
        scenario1_estimates(all, unique, billable);
        scenario2_hotKey(billable);
        scenario3_dedup(all);
        scenario4_exactlyOnce(billable);
        scenario5_watermark(all, billable);
        scenario6_approximate(billable);
        scenario7_lambdaKappa(billable);
        scenario8_fraud(unique);
    }

    static void scenario1_estimates(List<Click> all, List<Click> unique, List<Click> billable) {
        title("Cenário 1 — Estimativas (premissas declaradas) e a carga da demo");
        double perDay = 1e9, peak = 5, bytesPerClick = 200;
        double avg = perDay / 86_400;
        System.out.printf("  premissas: %,.0f cliques/dia · pico = %.0f× a média · %,.0f bytes por evento bruto%n", perDay, peak, bytesPerClick);
        System.out.printf("  média: %,.0f cliques/s · pico: %,.0f cliques/s · log bruto: %,.0f GB/dia%n",
                avg, avg * peak, perDay * bytesPerClick / 1e9);
        Set<Long> keys = new HashSet<>();
        for (Click c : billable) keys.add(ExactlyOnce.key(c));
        long dups = all.size() - unique.size(), bots = unique.size() - billable.size();
        System.out.printf("  carga da demo (10 min): %,d eventos chegam = %,d cliques únicos + %,d cópias; %,d são do robô%n",
                all.size(), unique.size(), dups, bots);
        System.out.printf("  cliques cobráveis: %,d em %,d linhas (anúncio, minuto) → %.1f cliques por linha agregada%n",
                billable.size(), keys.size(), (double) billable.size() / keys.size());
        long distinctAds = billable.stream().mapToInt(Click::ad).distinct().count();
        System.out.printf("  anúncios com clique: %,d de %,d (Zipf: a cauda longa recebe 1 ou 2 por minuto)%n", distinctAds, Workload.ADS + 1);
        System.out.println("  » O banco de agregados guarda linhas (anúncio, minuto), não cliques: escrita e consulta ficam muito menores.");
    }

    static void scenario2_hotKey(List<Click> billable) {
        title("Cenário 2 — Anúncio viral: partição quente (16 partições, cada consumidor agrega 150 cliques/s)");
        for (int salt : new int[]{1, 4, 16}) {
            HotPartition.Result r = HotPartition.run(billable, 16, 150, salt);
            System.out.printf("  sal %-2d: partição mais quente p%-2d · atraso máximo %,7d cliques = %6.1f s · zera em %3d s · demais partições ≤ %.1f s · 2ª etapa: %d somas%n",
                    salt, r.hottest(), r.maxLagEvents(), r.maxLagSeconds(), r.drainedAtSecond(), r.othersMaxLagSeconds(), r.secondStageMsgs());
        }
        System.out.println("  » Sem sal o viral (600/s) cai num consumidor de 150/s: o atraso cresce enquanto ele durar.");
        System.out.println("    Com sal, cada janela vira N parciais que uma 2ª etapa soma — custo pequeno e fixo por janela.");
    }

    static void scenario3_dedup(List<Click> all) {
        title("Cenário 3 — Duplicatas (retentativa do cliente e reentrega do consumidor) por click_id");
        long distinct = Dedup.distinct(all);
        Dedup.Result none = Dedup.none(all);
        System.out.printf("  sem dedup: %,d contados para %,d cliques reais → %,d a mais (%.2f%%)%n",
                none.accepted(), distinct, none.accepted() - distinct, 100.0 * (none.accepted() - distinct) / distinct);
        for (long win : new long[]{60_000, 600_000, 1_500_000}) {
            Dedup.Result r = Dedup.exactWindow(all, win);
            System.out.printf("  exato, janela %2d min: %,d cópias ainda contadas · pico de %,d ids na memória ≈ %,.1f MB (%d B/id)%n",
                    win / 60_000, r.duplicatesCounted(), r.peakIds(), r.memoryBytes() / 1e6, Dedup.BYTES_PER_ID);
        }
        for (double fpp : new double[]{0.01, 0.001}) {
            Dedup.Result r = Dedup.bloom(all, 1_500_000, fpp);
            System.out.printf("  Bloom %.1f%%, janela 25 min: %,d cópias contadas · %,d cliques LEGÍTIMOS descartados · %,.2f MB%n",
                    fpp * 100, r.duplicatesCounted(), r.legitDropped(), r.memoryBytes() / 1e6);
        }
        System.out.println("  » As retentativas chegam em segundos; as reentregas, depois de 12–20 min: a janela precisa cobri-las.");
        System.out.println("    O Bloom gasta muito menos memória, mas cada falso positivo é um clique cobrado a menos.");
    }

    static void scenario4_exactlyOnce(List<Click> billable) {
        title("Cenário 4 — Queda do consumidor no meio do lote (lotes de 1.000, 5 quedas)");
        int[] crashes = {50, 180, 300, 450, 700};
        for (ExactlyOnce.Mode m : ExactlyOnce.Mode.values()) {
            ExactlyOnce.Result r = ExactlyOnce.run(billable, m, 1_000, crashes);
            System.out.printf("  %-21s perdidos %,6d · duplicados %,6d · escritas no banco %,9d%n",
                    m, r.lost(), r.duplicated(), r.sinkWrites());
        }
        System.out.println("  » Só checkpoint (estado + offset juntos) + sink idempotente (upsert do total) chega a 0 e 0.");
        System.out.println("    E escreve menos: um upsert por chave tocada no lote, não um incremento por clique.");
    }

    static void scenario5_watermark(List<Click> all, List<Click> billable) {
        title("Cenário 5 — Janelas de 1 min por tempo do evento: quanto esperar pelos atrasados?");
        long truth = billable.size();
        for (long lateSec : new long[]{0, 10, 60, 300}) {
            Windows.Result r = Windows.run(all, lateSec * 1000, 0);
            System.out.printf("  watermark −%3d s: resultado %5.1f s após o fim do minuto · descartados %,6d (%.3f%%)%n",
                    lateSec, r.meanEmitDelaySec(), r.dropped(), 100.0 * r.dropped() / truth);
        }
        Windows.Result c = Windows.run(all, 10_000, 900_000);
        System.out.printf("  watermark −10 s + correção por 15 min: resultado %.1f s · %,d atualizações · descartados %,d (%.3f%%)%n",
                c.meanEmitDelaySec(), c.updates(), c.dropped(), 100.0 * c.dropped() / truth);
        System.out.println("  » Cada fração de perda a menos custa minutos de atraso em TODO resultado. Melhor: emitir cedo e corrigir com upsert.");
    }

    static void scenario6_approximate(List<Click> billable) {
        title("Cenário 6 — Painel aproximado × cobrança exata (chave = anúncio@minuto)");
        Map<String, Long> exact = Approx.exact(billable);
        System.out.printf("  exato: %,d chaves × ~%d B ≈ %,.2f MB%n", exact.size(), Approx.BYTES_PER_ENTRY, exact.size() * Approx.BYTES_PER_ENTRY / 1e6);
        for (double eps : new double[]{0.001, 0.0001, 0.00001}) {
            Approx.Cms r = Approx.cms(billable, exact, eps);
            System.out.printf("  Count-Min ε=%.5f: %,8.0f KB · top 50 erro médio %+.3f%% · cauda (≤5) erro médio %+.0f%%, %,d de %,d com >50%% · erro máx +%,d%n",
                    eps, r.bytes() / 1e3, r.topRelErr() * 100, r.tailRelErr() * 100, r.tailOverHalf(), r.tailKeys(), r.maxAbsErr());
        }
        for (int p : new int[]{10, 14}) {
            Approx.Hll h = Approx.hll(billable, p);
            System.out.printf("  HLL p=%d (%,d B): usuários únicos do viral ≈ %,.0f (exato %,d) → erro %+.2f%%%n",
                    p, h.bytes(), h.estimate(), h.exact(), h.relErr() * 100);
        }
        System.out.println("  » Sketch serve para 'top anúncios agora'; na cauda o erro passa do valor. Cobrança usa contagem exata.");
    }

    static void scenario7_lambdaKappa(List<Click> billable) {
        title("Cenário 7 — Bug conta cliques do app v2 em dobro: lambda × kappa, e reconciliação stream × batch");
        Map<Long, Long> correct = Reprocess.aggregate(billable, false);
        Map<Long, Long> buggy = Reprocess.aggregate(billable, true);
        Reprocess.Diff d = Reprocess.reconcile(buggy, correct, 0.01);
        System.out.printf("  stream com bug: %,d contados para %,d reais (+%.1f%%) · %,d de %,d linhas divergem do batch (>1%%)%n",
                d.totalStream(), d.totalBatch(), 100.0 * (d.totalStream() - d.totalBatch()) / d.totalBatch(), d.keysOff(), d.keys());
        double replayPerSec = 200_000, perDay = 1e9;
        System.out.printf("  kappa: corrigir o código e reler o log retido: %,d eventos aqui; um dia (%,.0f) a %,.0f eventos/s ≈ %.1f h%n",
                billable.size(), perDay, replayPerSec, perDay / replayPerSec / 3600);
        Reprocess.Diff after = Reprocess.reconcile(Reprocess.aggregate(billable, false), correct, 0.01);
        System.out.printf("  depois do replay: %,d linhas divergentes%n", after.keysOff());
        System.out.println("  lambda: o batch noturno (outro código) já estava certo; o erro dura até a noite e o bug precisa ser corrigido 2 vezes.");
        List<Click> arrival = new ArrayList<>(billable);
        arrival.sort((a, b) -> a.arriveMs() != b.arriveMs() ? Long.compare(a.arriveMs(), b.arriveMs()) : Long.compare(a.id(), b.id()));
        for (long late : new long[]{10_000, 300_000}) {
            Reprocess.Diff r = Reprocess.reconcile(Reprocess.streamWithWatermark(arrival, late), correct, 0.01);
            System.out.printf("  reconciliação, stream com watermark −%d s × batch: faltam %,d cliques (%.3f%%) · %,d de %,d linhas divergem >1%%%n",
                    late / 1000, r.totalBatch() - r.totalStream(), 100.0 * (r.totalBatch() - r.totalStream()) / r.totalBatch(), r.keysOff(), r.keys());
        }
        System.out.println("  » O stream dá a resposta rápida; o batch sobre o log completo é o número final da fatura.");
    }

    static void scenario8_fraud(List<Click> unique) {
        title("Cenário 8 — Fraude simples: robô de 1 IP clica 50/s no ad 42 durante 1 min (limite 30/min)");
        List<Fraud.Result> rs = List.of(
                Fraud.run("por IP", unique, c -> "ip" + c.ip(), 30),
                Fraud.run("por (IP, anúncio)", unique, c -> c.ip() + "/" + c.ad(), 30),
                Fraud.run("por (usuário, anúncio)", unique, c -> c.user() + "/" + c.ad(), 30));
        for (Fraud.Result r : rs) {
            System.out.printf("  regra %-23s robô pego %,5d de %,d (%5.1f%%) · legítimos marcados %,6d (%.2f%%)%n",
                    r.rule(), r.botFlagged(), r.botTotal(), 100.0 * r.botFlagged() / r.botTotal(), r.legitFlagged(), 100.0 * r.legitFlagged() / r.legitTotal());
        }
        System.out.println("  » IP sozinho confunde o NAT de um escritório com robô. Chave por usuário/dispositivo erra menos;");
        System.out.println("    em produção a regra é um sinal entre vários (e o clique suspeito vai para revisão, não some).");
    }
}
