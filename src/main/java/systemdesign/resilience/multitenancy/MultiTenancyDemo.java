package systemdesign.resilience.multitenancy;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de multi-tenancy e isolamento em 9 cenários.
 * Acompanhe a saída junto com docs/resilience/63-multi-tenancy.html.
 */
public class MultiTenancyDemo {

    static final int NOISY = Workload.NOISY;
    static final double FROM = Workload.SPIKE_FROM, TO = Workload.SPIKE_TO;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_tenants();
        scenario2_noisyNeighbor();
        scenario3_fairQueue();
        scenario4_quota();
        scenario5_bulkhead();
        scenario6_weighted();
        scenario7_shuffleSharding();
        scenario8_poolVsSilo();
        scenario9_hotTenant();
    }

    static void scenario1_tenants() {
        title("Cenário 1 — Um serviço, 40 tenants de cauda longa");
        double top1 = Workload.share(0), top5 = 0, bottomHalf = 0;
        for (int t = 0; t < 5; t++) top5 += Workload.share(t);
        for (int t = 20; t < 40; t++) bottomHalf += Workload.share(t);
        System.out.printf("  capacidade: %d workers × %.0f req/s = %.0f req/s; carga normal: %.0f req/s (60%%)%n",
                Workload.WORKERS, 1000 / Workload.SERVICE_MS, Workload.WORKERS * 1000 / Workload.SERVICE_MS, Workload.BASE_LOAD);
        System.out.printf("  o maior tenant manda %.1f%%; os 5 maiores, %.1f%%; os 20 menores juntos, %.1f%%%n", 100 * top1, 100 * top5, 100 * bottomHalf);
        System.out.printf("  o tenant %d (o 6º maior) manda normalmente %.0f req/s; no pico, de t=10 a 20 s, mais %.0f req/s%n",
                NOISY, Workload.baseRate(NOISY), Workload.SPIKE_RATE);
    }

    static void scenario2_noisyNeighbor() {
        title("Cenário 2 — Vizinho barulhento numa fila FIFO única");
        SharedService.Result calm = SharedService.run(Workload.generate(false, 1), Workload.WORKERS, new SharedService.Fifo(), null);
        SharedService.Result spike = SharedService.run(Workload.generate(true, 1), Workload.WORKERS, new SharedService.Fifo(), null);
        System.out.printf("  %-34s %14s %14s %18s%n", "", "p50 dos outros", "p99 dos outros", "p99 do barulhento");
        row("sem pico", calm);
        row("com pico (chegadas de 10 a 20 s)", spike);
        System.out.println("  » O tenant 5 sozinho passa a capacidade: a fila cresce para todos, e os outros 39 pagam a conta.");
    }

    static void scenario3_fairQueue() {
        title("Cenário 3 — Uma fila por tenant, atendidas em rodízio (deficit round robin)");
        SharedService.Result fifo = SharedService.run(Workload.generate(true, 1), Workload.WORKERS, new SharedService.Fifo(), null);
        SharedService.Result fair = SharedService.run(Workload.generate(true, 1), Workload.WORKERS, new SharedService.FairQueue(t -> 1), null);
        System.out.printf("  %-34s %14s %14s %18s%n", "", "p50 dos outros", "p99 dos outros", "p99 do barulhento");
        row("FIFO", fifo);
        row("rodízio por tenant", fair);
        System.out.printf("  atendidas do barulhento: FIFO %,d · rodízio %,d (o excesso espera na fila dele)%n", fifo.servedOf(NOISY), fair.servedOf(NOISY));
        System.out.println("  » No rodízio, mandar mais só aumenta a fila de quem manda. Os outros quase não sentem o pico.");
    }

    static void scenario4_quota() {
        title("Cenário 4 — Cota por tenant na entrada (token bucket, exemplo 01), com a fila FIFO");
        java.util.function.IntFunction<SharedService.Quota> quota = t -> new SharedService.Quota(Math.max(50, 3 * Workload.baseRate(t)), Math.max(50, 3 * Workload.baseRate(t)));
        SharedService.Result r = SharedService.run(Workload.generate(true, 1), Workload.WORKERS, new SharedService.Fifo(), quota);
        int othersRejected = 0;
        for (int t = 0; t < Workload.TENANTS; t++) if (t != NOISY) othersRejected += r.rejectedOf(t);
        System.out.printf("  cota: 3× a taxa normal de cada tenant (mínimo 50/s), rajada de 1 s · tenant 5: %.0f req/s%n", Math.max(50, 3 * Workload.baseRate(NOISY)));
        System.out.printf("  %-34s %14s %14s %18s%n", "", "p50 dos outros", "p99 dos outros", "p99 do barulhento");
        row("FIFO com cota", r);
        System.out.printf("  recusadas: do barulhento %,d (429 na hora) · dos outros %,d%n", r.rejectedOf(NOISY), othersRejected);
        System.out.println("  » A cota recusa o excesso antes de ele entrar na fila: rápido e barato. O custo é recusar acima da cota mesmo num momento em que haveria capacidade sobrando.");
    }

    static void scenario5_bulkhead() {
        title("Cenário 5 — Bulkhead por plano (exemplo 07): 8 workers para o plano A, 8 para o B");
        List<SharedService.Req> all = Workload.generate(true, 1);
        List<SharedService.Req> a = new ArrayList<>(), b = new ArrayList<>();
        for (SharedService.Req r : all) (r.tenant() % 2 == 0 ? a : b).add(r);
        SharedService.Result ra = SharedService.run(a, 8, new SharedService.Fifo(), null);
        SharedService.Result rb = SharedService.run(b, 8, new SharedService.Fifo(), null);
        SharedService.Result calmA = SharedService.run(split(Workload.generate(false, 1), 0), 8, new SharedService.Fifo(), null);
        System.out.printf("  o barulhento (tenant 5) é do plano B · tenants pares no A, ímpares no B%n");
        System.out.printf("  %-34s %14s %14s%n", "", "p50", "p99 (pico)");
        System.out.printf("  %-34s %11.1f ms %11.1f ms%n", "plano A, sem pico (referência)", calmA.percentile(t -> true, 0.50, FROM, TO), calmA.percentile(t -> true, 0.99, FROM, TO));
        System.out.printf("  %-34s %11.1f ms %11.1f ms%n", "plano A, com o pico no B", ra.percentile(t -> true, 0.50, FROM, TO), ra.percentile(t -> true, 0.99, FROM, TO));
        System.out.printf("  %-34s %11.1f ms %11.1f ms%n", "plano B, outros tenants", rb.percentile(t -> t != NOISY, 0.50, FROM, TO), rb.percentile(t -> t != NOISY, 0.99, FROM, TO));
        System.out.println("  » O compartimento protege quem está do outro lado. Quem divide o compartimento com o barulhento fica pior que no FIFO de 16 workers, porque tem metade da capacidade.");
    }

    static void scenario6_weighted() {
        title("Cenário 6 — Peso por plano: dois tenants sobrecarregando ao mesmo tempo");
        List<SharedService.Req> reqs = new ArrayList<>(Workload.generate(false, 2));
        Random rnd = new Random(3);
        Workload.poisson(reqs, rnd, 0, 1500, FROM, TO);
        Workload.poisson(reqs, rnd, 1, 1500, FROM, TO);
        reqs.sort(Comparator.comparingDouble(SharedService.Req::arrival));
        System.out.printf("  tenants 0 (premium) e 1 (básico) mandam +1.500 req/s cada, de t=10 a 20 s%n");
        System.out.printf("  %-28s %16s %16s %16s%n", "", "atendidas do 0", "atendidas do 1", "p99 dos outros");
        for (int w : new int[]{1, 3}) {
            int weight = w;
            SharedService.Result r = SharedService.run(reqs, Workload.WORKERS, new SharedService.FairQueue(t -> t == 0 ? weight : 1), null);
            int s0 = servedIn(r, 0), s1 = servedIn(r, 1);
            System.out.printf("  %-28s %,16d %,16d %13.1f ms%n", "peso do premium = " + w, s0, s1, r.percentile(t -> t > 1, 0.99, FROM, TO));
        }
        System.out.println("  atendidas = requisições com chegada entre 10 e 20 s que terminaram até 20 s");
        System.out.println("  » Com peso 3, o premium leva ~3 vezes o que o básico leva da capacidade disputada. Os pequenos continuam passando.");
    }

    static void scenario7_shuffleSharding() {
        title("Cenário 7 — Tenant venenoso: sharding simples × shuffle sharding (100 mil tenants)");
        System.out.printf("  %-26s %18s %18s %18s%n", "", "fora do ar", "teoria", "degradados");
        int[][] cfg = {{8, 2}, {16, 4}, {64, 4}};
        for (int[] c : cfg) {
            ShuffleSharding.Impact s = ShuffleSharding.simple(c[0], c[1], 100_000, 7);
            ShuffleSharding.Impact x = ShuffleSharding.shuffle(c[0], c[1], 100_000, 7);
            System.out.printf("  %-26s %17.3f%% %17.3f%% %18s%n", "simples N=" + c[0] + ", k=" + c[1], 100 * s.fullyDown(), 100 * s.theoryFullyDown(), "—");
            System.out.printf("  %-26s %17.3f%% %17.5f%% %17.1f%%%n", "shuffle N=" + c[0] + ", k=" + c[1], 100 * x.fullyDown(), 100 * x.theoryFullyDown(), 100 * x.degraded());
        }
        System.out.println("  fora do ar = todos os k workers do tenant são os que o venenoso derrubou; degradados = perdeu alguns, não todos");
        System.out.println("  » Com N=64 e k=4, um em 635 mil tenants compartilha exatamente os mesmos 4 workers do venenoso.");
    }

    static void scenario8_poolVsSilo() {
        title("Cenário 8 — Pool compartilhado × silo dedicado (40 tenants, um dia, picos em horas diferentes)");
        Capacity.PoolVsSilo r = Capacity.poolVsSilo(40, 11);
        System.out.printf("  silo para cada tenant (capacidade para o próprio pico): %.0f workers%n", r.siloWorkers());
        System.out.printf("  pool (capacidade para o pico da soma):                 %.0f workers (%.1f× menos)%n", r.poolWorkers(), r.siloWorkers() / r.poolWorkers());
        System.out.println("  » O pool é mais barato porque os picos não coincidem; o silo é o isolamento total. O meio-termo é silo só para os maiores.");
    }

    static void scenario9_hotTenant() {
        title("Cenário 9 — Tenant quente no banco: shards por hash(tenant_id), 1.000 tenants");
        System.out.printf("  %-10s %18s %22s %26s%n", "shards", "maior tenant", "maior shard ÷ média", "espalhando os 3 maiores");
        for (int shards : new int[]{4, 16, 64}) {
            Capacity.HotShard h = Capacity.hotTenant(1000, shards, 3);
            System.out.printf("  %-10d %17.1f%% %21.2f× %25.2f×%n", shards, 100 * h.largestTenantShare(), h.maxOverAvg(), h.maxOverAvgSplit());
        }
        System.out.println("  espalhar = chave (tenant_id, user_id) só para os grandes, que vão a todos os shards (ligue com o exemplo 29)");
        System.out.println("  » Mais shards não resolvem: o shard do maior tenant carrega pelo menos a fatia dele inteira.");
    }

    // ---------- helpers ----------

    static void row(String label, SharedService.Result r) {
        System.out.printf("  %-34s %11.1f ms %11.1f ms %15.1f ms%n", label,
                r.percentile(t -> t != NOISY, 0.50, FROM, TO), r.percentile(t -> t != NOISY, 0.99, FROM, TO), r.percentile(t -> t == NOISY, 0.99, FROM, TO));
    }

    static List<SharedService.Req> split(List<SharedService.Req> all, int parity) {
        List<SharedService.Req> out = new ArrayList<>();
        for (SharedService.Req r : all) if (r.tenant() % 2 == parity) out.add(r);
        return out;
    }

    static int servedIn(SharedService.Result r, int tenant) {
        int n = 0;
        for (double[] x : r.latency.getOrDefault(tenant, List.of())) if (x[0] >= FROM && x[0] < TO && x[0] + x[1] <= TO) n++;
        return n;
    }
}
