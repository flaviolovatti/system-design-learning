package systemdesign.traffic.connectionpool;

import static systemdesign.common.Console.title;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de connection pooling e head-of-line blocking em 8 cenários.
 * Acompanhe a saída junto com docs/traffic/69-connection-pooling.html.
 *
 * Os custos (RTT, handshake, CPU do banco, modelo de contenção) são premissas declaradas em {@link PoolSim}.
 */
public class ConnectionPoolDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_perRequestVsPool();
        scenario2_poolSize();
        scenario3_littlesLaw();
        scenario4_manyPools();
        scenario5_leak();
        scenario6_deadConnections();
        scenario7_headOfLine();
        scenario8_sticky();
    }

    static PoolSim.Config base() {
        PoolSim.Config c = new PoolSim.Config();
        c.durationMs = 30_000;
        return c;
    }

    static void scenario1_perRequestVsPool() {
        title("Cenário 1 — Abrir uma conexão por requisição × pool de 20 (banco com 8 núcleos)");
        System.out.println("  premissas: RTT 0,5 ms; abrir conexão = 4 RTT (TCP + TLS + startup/auth) + 3 ms de CPU no banco; consulta = 2 ms de CPU + 1 RTT; max_connections = 100");
        System.out.printf("  %-24s %9s %9s %9s %9s %14s %10s%n", "", "req/s ok", "p50", "p99", "CPU", "conexões/s", "recusadas");
        for (double lam : new double[]{500, 1_500}) {
            for (int pool : new int[]{-1, 20}) {
                PoolSim.Config c = base(); c.lambdaPerSec = lam; c.poolSize = pool;
                PoolSim.Result r = PoolSim.run(c);
                System.out.printf("  %-24s %9.0f %7.2f ms %7.2f ms %8.0f%% %14.0f %10s%n",
                        String.format("%,.0f req/s, %s", lam, pool < 0 ? "sem pool" : "pool 20"), r.throughput(), r.p(.5), r.p(.99),
                        100 * r.cpu(c.cores), r.newConnections / (c.durationMs / 1000), String.format("%,d", r.refused));
            }
        }
        System.out.println("  » Sem pool, 60% da CPU do banco vai para abrir conexões (3 ms de 5 ms por requisição) e a latência triplica.");
        System.out.println("  » A 1.500 req/s o banco satura: a fila de conexões abertas bate em max_connections e o resto é recusado.");
    }

    static void scenario2_poolSize() {
        title("Cenário 2 — Tamanho do pool com 3.000 req/s (precisa de 6 dos 8 núcleos)");
        System.out.println("  contenção (premissa): acima de 8 consultas ativas, o trabalho fica 1 + 0,1·(ativas − 8)/8 vezes mais caro");
        System.out.printf("  %6s %10s %9s %9s %12s %10s %8s %8s%n", "pool", "req/s ok", "p50", "p99", "espera p99", "timeouts", "CPU", "ativas");
        for (int pool : new int[]{2, 4, 8, 12, 16, 24, 32, 64, 128}) {
            PoolSim.Config c = base(); c.lambdaPerSec = 3_000; c.poolSize = pool;
            PoolSim.Result r = PoolSim.run(c);
            System.out.printf("  %6d %10.0f %7.2f ms %7.2f ms %9.2f ms %10s %7.0f%% %8d%n", pool, r.throughput(), r.p(.5), r.p(.99),
                    r.waitP(.99), String.format("%,d", r.timedOut), 100 * r.cpu(c.cores), r.maxActive);
        }
        System.out.println("  » Pequeno demais: requisições esperam uma conexão até o timeout (1 s). Grande demais: o banco recebe mais");
        System.out.println("    consultas ao mesmo tempo do que tem núcleos, cada uma fica mais lenta, as conexões demoram a voltar e a fila");
        System.out.println("    cresce sozinha: com 64 conexões o banco faz menos trabalho útil do que com 12.");
    }

    static void scenario3_littlesLaw() {
        title("Cenário 3 — Dimensionando: Lei de Little e a fórmula do HikariCP");
        double lam = 3_000, w = 2.0 + 0.5;
        System.out.printf("  L = λ · W = %,.0f req/s × %.1f ms = %.1f conexões ocupadas em média%n", lam, w, lam * w / 1000);
        System.out.printf("  com folga para picos (ocupação de 60%%): %.0f conexões%n", Math.ceil(lam * w / 1000 / 0.6));
        System.out.printf("  HikariCP (referência conhecida): núcleos × 2 + discos = 8 × 2 + 1 = %d conexões%n", 8 * 2 + 1);
        PoolSim.Config c = base(); c.lambdaPerSec = lam; c.poolSize = 13;
        PoolSim.Result r = PoolSim.run(c);
        System.out.printf("  pool 13 medido: p99 %.2f ms, espera p99 %.2f ms, %,d timeouts%n", r.p(.99), r.waitP(.99), r.timedOut);
        System.out.println("  » O pool é dimensionado pelo banco (núcleos, discos), não pelo número de threads da aplicação.");
    }

    static void scenario4_manyPools() {
        title("Cenário 4 — 20 serviços × 10 réplicas × pool de 20, contra um pooler (PgBouncer, modo transação)");
        int replicas = 200, perPool = 20;
        double totalLam = 3_000;
        System.out.printf("  conexões abertas no banco, pools cheios (minimumIdle = máximo, padrão do HikariCP): %,d%n", replicas * perPool);
        System.out.printf("  memória a ~10 MB por conexão (premissa, um processo por conexão no Postgres): %.1f GB; max_connections padrão: 100%n",
                replicas * perPool * 10 / 1024.0);
        PoolSim.Config one = base(); one.lambdaPerSec = totalLam / replicas; one.poolSize = perPool;
        PoolSim.Result r1 = PoolSim.run(one);
        System.out.printf("  cada réplica (15 req/s) usa no máximo %d das suas 20 conexões ao mesmo tempo%n", r1.maxActive);
        System.out.printf("  %-28s %10s %9s %12s %10s%n", "pooler com N conexões reais", "req/s ok", "p99", "espera p99", "timeouts");
        for (int n : new int[]{8, 12, 16, 24, 40}) {
            PoolSim.Config c = base(); c.lambdaPerSec = totalLam; c.poolSize = n; c.rttMs = 0.5 + 0.2;   // um salto a mais
            PoolSim.Result r = PoolSim.run(c);
            System.out.printf("  %-28s %10.0f %7.2f ms %9.2f ms %10s%n", n + " conexões", r.throughput(), r.p(.99), r.waitP(.99), String.format("%,d", r.timedOut));
        }
        System.out.println("  » A carga total pede ~8 conexões ativas (3.000 × 2,7 ms). As outras ~3.990 só ocupam memória do banco.");
        System.out.println("  » O pooler também precisa ser pequeno: com 8 falta capacidade; com 40, picos colocam mais consultas que");
        System.out.println("    núcleos no banco ao mesmo tempo e a contenção volta (o mesmo efeito do cenário 2).");
        System.out.println("  » No modo transação, a conexão real só fica com o cliente durante a transação: SET de sessão, prepared");
        System.out.println("    statements e advisory locks não sobrevivem entre transações.");
    }

    static void scenario5_leak() {
        title("Cenário 5 — Vazamento: 1 em cada 500 requisições esquece de devolver a conexão (pool 10, 200 req/s, 120 s)");
        System.out.printf("  %-30s %10s %10s %16s %18s%n", "", "concluídas", "timeouts", "pool esgotou em", "esperando juntas");
        for (double[] v : new double[][]{{0, 1_000}, {1.0 / 500, 30_000}, {1.0 / 500, 1_000}}) {
            PoolSim.Config c = base(); c.durationMs = 120_000; c.lambdaPerSec = 200; c.poolSize = 10;
            c.leakProb = v[0]; c.acquireTimeoutMs = v[1];
            PoolSim.Result r = PoolSim.run(c);
            String label = v[0] == 0 ? "try-with-resources (sem vazar)" : String.format("vaza, timeout de %.0f s", v[1] / 1000);
            System.out.printf("  %-30s %,10d %,10d %16s %,18d%n", label, r.completed, r.timedOut,
                    r.exhaustedAtMs < 0 ? "—" : String.format("%.1f s", r.exhaustedAtMs / 1000), r.maxWaiting);
        }
        System.out.println("  » 0,2% das requisições vazando esgotam o pool em ~30 s. Daí em diante toda requisição espera o timeout e falha.");
        System.out.println("    O timeout não muda quantas falham; muda quantas ficam presas esperando (threads, memória, clientes):");
        System.out.println("    com 30 s (o padrão do HikariCP), milhares ao mesmo tempo; com 1 s, centenas, e o erro aparece logo.");
        System.out.println("  » leakDetectionThreshold registra quem pegou a conexão e não devolveu; o conserto é devolver sempre (finally).");
    }

    static void scenario6_deadConnections() {
        title("Cenário 6 — Conexões mortas: NAT que derruba conexões ociosas há 350 s (rajadas de 1.000 req a cada 10 min)");
        System.out.println("  premissa: quem usa uma conexão morta fica ~15 s esperando as retransmissões TCP antes de reconectar");
        System.out.printf("  %-32s %12s %10s %10s %10s %12s%n", "", "penduradas", "p50", "p99", "máximo", "reconexões");
        for (DeadConnections.Policy p : DeadConnections.Policy.values()) {
            DeadConnections.Result r = DeadConnections.run(p, 5);
            String label = switch (p) {
                case NOTHING -> "nada";
                case KEEPALIVE -> "keepalive a cada 60 s";
                case MAX_IDLE -> "fechar ociosas há mais de 300 s";
            };
            System.out.printf("  %-32s %,12d %7.1f ms %7.1f ms %7.0f ms %,12d%n", label, r.hung(), r.p50(), r.p99(), r.max(), r.reconnects());
        }
        System.out.println("  » As 10 conexões do pool morrem juntas no intervalo entre rajadas, e a rajada seguinte começa travada.");
        System.out.println("  » Manter vivas (keepalive) ou aposentar antes do limite da infraestrutura (idleTimeout/maxLifetime) resolve.");
    }

    static void scenario7_headOfLine() {
        title("Cenário 7 — Head-of-line blocking: 20 respostas, a 4ª leva 300 ms para ser gerada (RTT 40 ms)");
        System.out.printf("  %-26s %10s %10s %10s %10s%n", "", "sem perda", "1% perda", "2% perda", "5% perda");
        for (HolSim.Mode m : HolSim.Mode.values()) {
            StringBuilder sb = new StringBuilder();
            for (double loss : new double[]{0, 0.01, 0.02, 0.05}) {
                double[] medians = new double[300];
                for (int run = 0; run < 300; run++) {
                    double[] done = HolSim.run(m, loss, new Random(run));
                    double[] s = done.clone(); Arrays.sort(s);
                    medians[run] = s[HolSim.N / 2];
                }
                Arrays.sort(medians);
                sb.append(String.format(" %7.0f ms", medians[150]));
            }
            String label = switch (m) {
                case H1_ONE -> "HTTP/1.1, 1 conexão";
                case H1_SIX -> "HTTP/1.1, 6 conexões";
                case H1_PIPELINE -> "HTTP/1.1 com pipelining";
                case H2 -> "HTTP/2, 1 conexão (TCP)";
                case H3 -> "HTTP/3 (QUIC)";
            };
            System.out.printf("  %-26s%s%n", label, sb);
        }
        System.out.println("  tempo até a resposta mediana ficar completa (mediana de 300 execuções)");
        double[] h2 = HolSim.run(HolSim.Mode.H2, 0.02, new Random(7)), h3 = HolSim.run(HolSim.Mode.H3, 0.02, new Random(7));
        int slower = 0;
        for (int i = 0; i < HolSim.N; i++) if (h2[i] > h3[i] + 1) slower++;
        System.out.printf("  com 2%% de perda, numa mesma execução: %d de 20 respostas terminam depois no HTTP/2 do que no HTTP/3%n", slower);
        System.out.println("  » No pipelining, a resposta lenta segura todas as de trás (respostas em ordem). No HTTP/2 isso some,");
        System.out.println("    mas um pacote perdido trava todos os streams da conexão TCP. O QUIC só trava o stream do pacote perdido.");
    }

    static void scenario8_sticky() {
        title("Cenário 8 — Conexões longas grudam: um 5º backend entra em t = 60 s (100 clientes HTTP/2 atrás de um LB L4)");
        System.out.printf("  %-28s %8s %8s %8s %8s %8s%n", "fatia do backend novo", "1º min", "2º min", "3º min", "4º min", "5º min");
        for (double age : new double[]{0, 300_000, 60_000}) {
            double[] s = StickyConnections.newBackendShare(age, 3);
            String label = age <= 0 ? "conexões eternas" : String.format("idade máxima %.0f s", age / 1000);
            System.out.printf("  %-28s %7.1f%% %7.1f%% %7.1f%% %7.1f%% %7.1f%%%n", label, 100 * s[0], 100 * s[1], 100 * s[2], 100 * s[3], 100 * s[4]);
        }
        System.out.println("  o ideal com 5 backends é 20%");
        System.out.println("  » O balanceador L4 só decide quando a conexão abre. Sem renovar conexões, o backend novo fica ocioso.");
        System.out.println("  » Saídas: MAX_CONNECTION_AGE no servidor gRPC, ou balancear por requisição (L7: Envoy, cliente com lista).");
    }
}
