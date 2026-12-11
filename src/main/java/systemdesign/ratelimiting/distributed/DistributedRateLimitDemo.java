package systemdesign.ratelimiting.distributed;

import static systemdesign.common.Console.title;

import java.util.Random;

import systemdesign.ratelimiting.distributed.Limiters.AsyncDelta;
import systemdesign.ratelimiting.distributed.Limiters.Central;
import systemdesign.ratelimiting.distributed.Limiters.Lease;
import systemdesign.ratelimiting.distributed.Limiters.LocalSplit;
import systemdesign.ratelimiting.distributed.Limiters.OnFailure;
import systemdesign.ratelimiting.distributed.Sim.Lb;
import systemdesign.ratelimiting.distributed.Sim.Result;
import systemdesign.ratelimiting.distributed.Sim.Rtt;

/**
 * Exemplo 79: rate limiting distribuído. Um cliente tem limite global de 1.000 requisições por minuto,
 * mas é atendido por N gateways atrás de um balanceador. Cada estratégia é medida em 10 minutos de
 * tráfego simulado: quanto passa acima do limite, quanto é rejeitado sem motivo e quanto custa.
 */
public final class DistributedRateLimitDemo {

    private DistributedRateLimitDemo() {
    }

    static final int L = 1000;
    static final int N = 8;
    static final long RUN = 10 * Sim.WINDOW;
    /** Redis na mesma zona: mediana 0,5 ms, cauda lognormal. */
    static final Rtt REDIS = Rtt.lognormal(0.5, 0.5);

    public static void main(String[] args) {
        localSplit();
        central();
        race();
        async();
        leases();
        Extras.algorithms();
        Extras.hotKey();
        Extras.layered();
        Extras.regions();
    }

    record Traffic(long[] t, int[] gw) {
    }

    static Traffic traffic(long seed, double perMinute, int n, Lb lb, int sticky) {
        Random r = new Random(seed);
        long[] t = Sim.poisson(r, perMinute, 0, RUN);
        return new Traffic(t, Sim.assign(r, t.length, n, lb, sticky, null));
    }

    static void header() {
        System.out.println("  estratégia                         aceitas/min   acima do limite   rejeitadas sem motivo   chamadas/req   p99 extra");
    }

    static void row(Result r) {
        int minutes = r.allowedPerMin().length;
        System.out.printf("  %-34s %9.1f   %15d   %21d   %12.3f   %6.2f ms%n", r.name(),
                (double) r.allowed() / minutes, r.over(), r.wrong(), r.callsPerReq(), r.p99());
    }

    static Result run(Sim.Limiter lim, Traffic tr) {
        return Sim.run(lim, tr.t(), tr.gw(), L, REDIS, 7);
    }

    // 1 -----------------------------------------------------------------------------------------
    static void localSplit() {
        title("1. Limite local: cada um dos 8 gateways aplica 1.000/8 = 125 por minuto");
        System.out.println("Limite global: 1.000 req/min por cliente. 10 minutos de tráfego Poisson. \"Sem motivo\" = o cliente estava abaixo");
        System.out.println("de 1.000 no minuto e mesmo assim levou 429. Os números somam os 10 minutos.");
        Object[][] profiles = {
                {"900/min, round-robin", 900.0, Lb.ROUND_ROBIN, 0},
                {"900/min, balanceamento aleatório", 900.0, Lb.RANDOM, 0},
                {"900/min, 2 conexões keep-alive", 900.0, Lb.STICKY, 2},
                {"3.000/min, aleatório", 3000.0, Lb.RANDOM, 0},
                {"3.000/min, 2 conexões keep-alive", 3000.0, Lb.STICKY, 2},
        };
        for (Object[] p : profiles) {
            Traffic tr = traffic(11, (double) p[1], N, (Lb) p[2], (int) p[3]);
            System.out.println();
            System.out.println("cliente: " + p[0]);
            header();
            row(run(new LocalSplit(L, N), tr));
            row(run(new Central(L), tr));
        }
        System.out.println();
        System.out.println("Com 2 conexões presas a 2 gateways, o cliente só usa 2 × 125 = 250 dos seus 1.000.");
        System.out.println("Se o autoscaling muda N de 8 para 16, o limite de cada gateway (L/N) também muda, e todos precisam saber.");
    }

    // 2 -----------------------------------------------------------------------------------------
    static void central() {
        title("2. Contador central (Redis INCR + EXPIRE) e o que fazer quando ele cai");
        System.out.println("3.000 req/min, 8 gateways, aleatório. O Redis fica fora do minuto 3:00 ao 3:30 (30 s).");
        Traffic tr = traffic(21, 3000, N, Lb.RANDOM, 0);
        header();
        row(run(new Central(L), tr));
        for (OnFailure f : OnFailure.values()) row(run(new Central(L).outage(180_000, 210_000, f, N), tr));
        Traffic low = traffic(22, 900, N, Lb.RANDOM, 0);
        System.out.println();
        System.out.println("O mesmo, com um cliente que está abaixo do limite (900/min):");
        header();
        for (OnFailure f : OnFailure.values()) row(run(new Central(L).outage(180_000, 210_000, f, N), low));
        System.out.println();
        System.out.println("E com um script a 60.000/min durante a queda:");
        Traffic abuse = traffic(23, 60_000, N, Lb.RANDOM, 0);
        header();
        for (OnFailure f : OnFailure.values()) row(run(new Central(L).outage(180_000, 210_000, f, N), abuse));
        System.out.println();
        System.out.println("Depois que o Redis volta, ele não sabe o que os gateways admitiram sozinhos: no minuto 3 o L/N local soma 1.000 e o central mais 1.000.");
        System.out.println("Cada requisição espera uma ida e volta ao Redis (mediana 0,5 ms). A coluna p99 extra é essa espera.");
    }

    // 3 -----------------------------------------------------------------------------------------
    static void race() {
        title("3. A corrida do ler-depois-escrever: GET, compara, SET sem atomicidade");
        System.out.println("Um script dispara uma rajada em 8 gateways; o limite é 1.000 no minuto. RTT ao Redis ~0,5 ms.");
        System.out.println();
        System.out.println("  rajada             INCR atômico (Lua)   GET + INCR   GET + SET (count+1)   contador final GET+SET");
        for (int rate : new int[] {500, 2000, 5000, 20000}) {
            Race.Outcome o = Race.run(rate, 3000, 0.5, 31);
            System.out.printf("  %6d req/s       %18d   %10d   %19d   %22d%n", rate, o.atomic(), o.getIncr(), o.getSet(), o.finalCounter());
        }
        System.out.println();
        System.out.println("3.000 requisições em cada rajada. GET + INCR conta certo, mas admite as que leram antes do INCR das outras.");
        System.out.println("GET + SET perde atualizações: o contador final fica abaixo do número de admitidas, e o excesso cresce com a taxa.");
    }

    // 4 -----------------------------------------------------------------------------------------
    static void async() {
        title("4. Sincronização assíncrona: cada gateway conta local e manda o delta a cada T ms");
        System.out.println("Nenhuma requisição espera a rede. O preço é o atraso: entre duas sincronizações, ninguém vê o que os outros admitiram.");
        System.out.println();
        System.out.println("acima do limite por minuto (média de 10 minutos), cliente a 3.000/min, aleatório:");
        long[] periods = {10, 100, 1000, 5000};
        int[] ns = {2, 8, 32};
        System.out.print("  T \\ N      ");
        for (int n : ns) System.out.printf("%12s", "N = " + n);
        System.out.println("     chamadas/req (N = 8)");
        for (long T : periods) {
            System.out.printf("  %6d ms  ", T);
            double calls8 = 0;
            for (int n : ns) {
                Traffic tr = traffic(41, 3000, n, Lb.RANDOM, 0);
                Result r = run(new AsyncDelta(L, n, T, false), tr);
                System.out.printf("%12.1f", r.over() / 10.0);
                if (n == 8) calls8 = r.callsPerReq();
            }
            System.out.printf("     %10.3f%n", calls8);
        }
        System.out.println();
        System.out.println("Um script a 60.000/min (1.000 req/s) o tempo todo, N = 8:");
        Traffic burst = traffic(42, 60_000, N, Lb.RANDOM, 0);
        header();
        for (long T : periods) row(run(new AsyncDelta(L, N, T, false), burst));
        for (long T : new long[] {100, 1000}) row(run(new AsyncDelta(L, N, T, true), burst));
        System.out.println();
        System.out.println("A variante ×N supõe que os outros gateways viram o mesmo que este. Com o cliente preso a 1 conexão (980/min), ela erra para o outro lado:");
        Traffic stick = traffic(43, 980, N, Lb.STICKY, 1);
        header();
        row(run(new AsyncDelta(L, N, 1000, false), stick));
        row(run(new AsyncDelta(L, N, 1000, true), stick));
    }

    // 5 -----------------------------------------------------------------------------------------
    static void leases() {
        title("5. Cotas (leases): o gateway pega um lote de fichas e gasta localmente");
        System.out.println("DECRBY atômico no saldo do minuto. Fichas que o gateway não gastou em 2 s voltam ao saldo; com o saldo zerado, ele pergunta de novo a cada 1 s.");
        System.out.println("Nunca passa do limite: o central só entrega o que tem. O risco é o contrário, fichas presas num gateway que não recebe mais tráfego.");
        Traffic over = traffic(51, 3000, N, Lb.RANDOM, 0);
        Traffic under = traffic(52, 950, N, Lb.RANDOM, 0);
        System.out.println();
        System.out.println("cliente a 3.000/min:");
        header();
        row(run(new Central(L), over));
        for (int b : new int[] {1, 10, 50, 125}) row(run(new Lease(L, N, b, 2000), over));
        System.out.println();
        System.out.println("cliente a 950/min, logo abaixo do limite:");
        header();
        for (int b : new int[] {1, 10, 50, 125}) row(run(new Lease(L, N, b, 2000), under));
    }
}
