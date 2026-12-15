package systemdesign.traffic.discovery;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Demo de service discovery e balanceamento global em 7 cenários.
 * Acompanhe a saída junto com docs/traffic/46-service-discovery.html.
 *
 * Todos os tempos são simulados. Falha = a requisição foi para um endereço que não responde (processo morto,
 * IP que não existe mais, região fora do ar) ou estava em andamento quando o processo morreu. Não há retentativa:
 * a demo conta o que chegaria ao cliente antes de qualquer retry.
 */
public class DiscoveryDemo {

    static final double SEC = 1000, MIN = 60 * SEC;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_staticVsRegistry();
        scenario2_crashAndTtl();
        scenario3_dnsTtl();
        scenario4_deploy();
        scenario5_newInstanceShare();
        scenario6_registryPartition();
        scenario7_globalFailover();
    }

    /** Autoscaling troca uma instância a cada 30 s: a lista do arquivo de configuração envelhece. */
    static void scenario1_staticVsRegistry() {
        title("Cenário 1 — Lista fixa × registro: uma instância trocada a cada 30 s (10 instâncias, 500 req/s, 10 min)");
        System.out.printf("  %-10s %s%n", "minuto", "falhas: lista fixa no config | registro (cliente pergunta a cada 5 s)");
        Fleet[] fleets = new Fleet[2];
        for (int v = 0; v < 2; v++) {
            Sim sim = new Sim(11);
            Registry reg = new Registry(sim, 10 * SEC);
            Fleet f = new Fleet(sim, reg, v == 0 ? Fleet.Source.STATIC : Fleet.Source.REGISTRY, MIN);
            List<Instance> live = new ArrayList<>(f.bootstrap(10, "a", SEC));
            f.addClients(50, 5 * SEC, 0, 0, 10 * MIN);
            f.traffic(500, 0, 10 * MIN);
            for (int k = 1; k <= 19; k++) {
                double t = k * 30 * SEC;
                sim.at(t, () -> {
                    live.add(f.launch("a", 5 * SEC, SEC));
                    Instance old = live.remove(0);
                    sim.after(5 * SEC, () -> f.stop(old, true, 6 * SEC));   // a nova já está pronta: a velha sai com calma
                });
            }
            sim.runUntil(10 * MIN + 5 * SEC);
            fleets[v] = f;
        }
        for (int m = 0; m < 10; m++) {
            System.out.printf("  %-10s %25s | %s%n", m + "–" + (m + 1), pct(fleets[0].failureRate(m * MIN, (m + 1) * MIN)),
                    pct(fleets[1].failureRate(m * MIN, (m + 1) * MIN)));
        }
        System.out.printf("  total: lista fixa %s das %s requisições · registro %s%n", pct(fleets[0].failureRate()), fmt(fleets[0].sent), pct(fleets[1].failureRate()));
        System.out.println("  » A lista fixa não aprende os IPs novos: a cada troca, uma instância a menos funciona, até não sobrar nenhuma.");
        System.out.println("  » Com o registro, a instância nova se anuncia quando fica pronta, e a velha avisa antes de sair.");
    }

    /** Crash sem aviso: o registro só descobre quando o lease vence. */
    static void scenario2_crashAndTtl() {
        title("Cenário 2 — Crash sem aviso: quanto tempo o registro anuncia uma instância morta (10 instâncias, 1.000 req/s)");
        System.out.printf("  %-22s %-16s %12s %18s%n", "TTL do lease", "health check", "falhas", "última falha");
        for (double ttl : new double[]{3 * SEC, 10 * SEC, 30 * SEC}) {
            for (boolean passive : new boolean[]{false, true}) {
                Sim sim = new Sim(21);
                Registry reg = new Registry(sim, ttl);
                Fleet f = new Fleet(sim, reg, Fleet.Source.REGISTRY, SEC);
                f.passiveHealthCheck = passive;
                List<Instance> live = f.bootstrap(10, "a", SEC);
                f.addClients(50, 5 * SEC, 0, 0, 90 * SEC);
                f.traffic(1000, 0, 90 * SEC);
                sim.at(10 * SEC, () -> f.crash(live.get(3)));
                sim.runUntil(90 * SEC);
                System.out.printf("  %-22s %-16s %12s %15.1f s%n", (int) (ttl / SEC) + " s (heartbeat 1 s)", passive ? "passivo (ejeta)" : "só o registro",
                        fmt(f.failures()), lastFailureAfter(f, 10 * SEC) / SEC);
            }
        }
        System.out.println("  última falha = tempo, depois do crash, até a última requisição mandada para a instância morta");
        System.out.println("  » Sem health check no cliente, a janela é TTL + o intervalo de consulta do cliente (5 s): ~1/10 do tráfego falha nela.");
        System.out.println("  » Com o passivo, cada cliente para na primeira falha: ~50 (uma por cliente) + ~11 que estavam em andamento no crash.");
        System.out.println("  » Com TTL de 30 s, a ejeção de 30 s vence antes do lease: alguns clientes tentam de novo a instância que o registro ainda anuncia.");
    }

    /** DNS: a resposta fica guardada pelo TTL, e alguns clientes nunca perguntam de novo. */
    static void scenario3_dnsTtl() {
        title("Cenário 3 — DNS: o registro sai do DNS em t=10 s e o processo para na hora (200 clientes, 200 req/s, 35 min)");
        System.out.printf("  %-10s %-26s %12s %26s%n", "TTL", "clientes", "falhas", "falhas < 0,1% a partir de");
        for (double ttl : new double[]{5 * SEC, 60 * SEC, 300 * SEC}) {
            for (double stubborn : new double[]{0, 0.05}) {
                Sim sim = new Sim(31);
                Registry dns = new Registry(sim, 3600 * SEC);
                Fleet f = new Fleet(sim, dns, Fleet.Source.DNS, 10 * SEC);
                List<Instance> live = f.bootstrap(10, "a", SEC);
                f.addClients(200, ttl, stubborn, 30 * MIN, 35 * MIN);
                f.traffic(200, 0, 35 * MIN);
                sim.at(10 * SEC, () -> f.stop(live.get(0), true, 0));
                sim.runUntil(35 * MIN);
                double settled = settledAfter(f, 10 * SEC, 0.001);
                System.out.printf("  %-10s %-26s %12s %26s%n", (int) (ttl / SEC) + " s", stubborn == 0 ? "todos respeitam o TTL" : "5% guardam por 30 min",
                        fmt(f.failures()), settled < 0 ? "não estabilizou" : String.format("%.0f s depois", settled / SEC));
            }
        }
        System.out.println("  » O TTL é o pior caso para quem respeita. Mas resolvedores, bibliotecas e a JVM (networkaddress.cache.ttl) podem guardar por mais tempo.");
        System.out.println("  » Por isso DNS é ruim para endpoints que mudam a cada deploy: serve para apontar para algo estável (um load balancer).");
    }

    /** Rolling deploy: a diferença entre matar, desregistrar e drenar. */
    static void scenario4_deploy() {
        title("Cenário 4 — Rolling deploy de 10 instâncias (1.000 req/s, cliente consulta o registro a cada 5 s, TTL 10 s)");
        System.out.printf("  %-44s %10s %12s %14s%n", "como a instância velha sai", "recusadas", "em andamento", "total perdido");
        String[] labels = {"mata o processo (sem avisar)", "desregistra e mata na hora", "desregistra, espera 6 s (drena) e mata"};
        double[][] modes = {{0, 0}, {1, 0}, {1, 6 * SEC}};
        for (int v = 0; v < 3; v++) {
            Sim sim = new Sim(41);
            Registry reg = new Registry(sim, 10 * SEC);
            Fleet f = new Fleet(sim, reg, Fleet.Source.REGISTRY, SEC);
            List<Instance> live = new ArrayList<>(f.bootstrap(10, "a", SEC));
            f.addClients(50, 5 * SEC, 0, 0, 5 * MIN);
            f.traffic(1000, 0, 5 * MIN);
            double[] mode = modes[v];
            for (int k = 0; k < 10; k++) {
                sim.at(10 * SEC + k * 20 * SEC, () -> {
                    live.add(f.launch("a", 5 * SEC, SEC));
                    Instance old = live.remove(0);
                    sim.after(6 * SEC, () -> f.stop(old, mode[0] == 1, mode[1]));
                });
            }
            sim.runUntil(5 * MIN);
            System.out.printf("  %-44s %10s %12s %14s%n", labels[v], fmt(f.refused), fmt(f.lostInFlight), fmt(f.failures()) + " (" + pct(f.failureRate()) + ")");
        }
        System.out.println("  » Desregistrar sem esperar ainda perde: os clientes só veem a mudança na próxima consulta (até 5 s depois).");
        System.out.println("  » Drenar = sair da lista, esperar todos os clientes atualizarem e as requisições em andamento terminarem, e só então parar.");
        System.out.println("  » No Kubernetes: o endpoint sai do Service e um preStop com sleep segura o SIGTERM enquanto o tráfego para de chegar.");
    }

    /** Quanto tempo uma instância nova leva para receber a parte dela do tráfego. */
    static void scenario5_newInstanceShare() {
        title("Cenário 5 — Escalar de 4 para 5 instâncias: quando a nova recebe a parte dela (20%)?");
        System.out.printf("  %-46s %22s %22s%n", "quem descobre", "≥ 10% do tráfego após", "≥ 18% do tráfego após");
        String[] labels = {"load balancer na frente, consulta a cada 1 s", "50 clientes, consultam a cada 5 s", "50 clientes, consultam a cada 30 s", "50 clientes com watch (push, ~100 ms)"};
        double[][] cfg = {{1, SEC}, {50, 5 * SEC}, {50, 30 * SEC}, {50, 100}};
        for (int v = 0; v < labels.length; v++) {
            Sim sim = new Sim(51);
            Registry reg = new Registry(sim, 10 * SEC);
            Fleet f = new Fleet(sim, reg, Fleet.Source.REGISTRY, SEC);
            f.bootstrap(4, "a", SEC);
            f.addClients((int) cfg[v][0], cfg[v][1], 0, 0, 2 * MIN);
            f.traffic(2000, 0, 2 * MIN);
            Instance[] fresh = new Instance[1];
            sim.at(10 * SEC, () -> {
                fresh[0] = f.spawn("a");
                reg.register(fresh[0]);
                reg.startHeartbeats(fresh[0], SEC);
            });
            double[] reach = {-1, -1};
            long[] prev = {0, 0};
            sim.every(10 * SEC + 500, 500, 2 * MIN, () -> {
                long total = 0;
                for (Instance i : f.instances) total += i.served;
                long dn = fresh[0].served - prev[0], dt = total - prev[1];
                prev[0] = fresh[0].served;
                prev[1] = total;
                double share = dt == 0 ? 0 : (double) dn / dt;
                if (reach[0] < 0 && share >= 0.10) reach[0] = sim.now - 10 * SEC;
                if (reach[1] < 0 && share >= 0.18) reach[1] = sim.now - 10 * SEC;
            });
            sim.runUntil(2 * MIN);
            System.out.printf("  %-46s %20.1f s %20.1f s%n", labels[v], reach[0] / SEC, reach[1] / SEC);
        }
        System.out.println("  medido em janelas de 0,5 s; o tempo inclui a metade de janela da amostragem");
        System.out.println("  » No servidor (um LB na frente), uma consulta só muda o tráfego de todo mundo de uma vez.");
        System.out.println("  » No cliente, cada um descobre na sua hora: a instância nova esquenta aos poucos, no ritmo do intervalo de consulta.");
    }

    /** O registro também é um sistema distribuído: numa partição, escolhe entre consistência e disponibilidade. */
    static void scenario6_registryPartition() {
        title("Cenário 6 — Partição entre zonas: a zona B (4 instâncias, 1 nó do registro, 25 clientes) fica isolada por 2 min");
        System.out.println("  durante a partição: a instância B2 cai (t=30 s) e a nova B5 sobe na zona B (t=40 s); TTL do lease 30 s");
        System.out.printf("  %-56s %16s %18s%n", "registro (visto pelos clientes da zona B)", "falhas na zona B", "requisições na B5");
        String[] labels = {"consistente (etcd/ZooKeeper): sem quórum, não muda", "disponível (Eureka) com expiração normal", "disponível com self-preservation (não expira)"};
        for (int v = 0; v < 3; v++) {
            Sim sim = new Sim(61);
            Registry bNode = new Registry(sim, 30 * SEC);
            Fleet f = new Fleet(sim, bNode, v == 0 ? Fleet.Source.STATIC : Fleet.Source.REGISTRY, SEC);
            // a zona A estava no registro antes da partição; agora os heartbeats dela não chegam ao nó B
            for (int k = 0; k < 6; k++) bNode.register(f.spawn("a"));
            List<Instance> zoneB = f.bootstrap(4, "b", SEC);
            if (v == 2) bNode.expirationEnabled = false;
            f.addClients(25, 5 * SEC, 0, 0, 2 * MIN);
            f.reachable = i -> i.zone.equals("b");          // da zona B, a zona A não responde
            f.traffic(500, 0, 2 * MIN);
            Instance[] b5 = new Instance[1];
            sim.at(30 * SEC, () -> f.crash(zoneB.get(1)));
            final int variant = v;
            sim.at(40 * SEC, () -> {
                b5[0] = f.spawn("b");
                if (variant != 0) {                         // consistente: o nó B, sem quórum, recusa o registro
                    bNode.register(b5[0]);
                    bNode.startHeartbeats(b5[0], SEC);
                }
            });
            sim.runUntil(2 * MIN);
            System.out.printf("  %-56s %16s %18s%n", labels[v], pct(f.failureRate()), fmt(b5[0].served));
        }
        System.out.println("  » Consistente: a zona B fica com a foto de antes da partição. Não aprende a B5 nem esquece a B2 nem a zona A.");
        System.out.println("  » Disponível: o nó B continua aceitando registros e expira quem parou de renovar, inclusive a zona A, que só está longe.");
        System.out.println("  » Self-preservation é a aposta contrária: \"se muita gente sumiu de uma vez, o problema deve ser a minha rede\".");
    }

    /** Uma região inteira cai: quanto tempo até o tráfego ir para a outra. */
    static void scenario7_globalFailover() {
        title("Cenário 7 — A região A cai em t=60 s (500 clientes perto da A, 1 requisição/s cada, 20 min)");
        System.out.printf("  %-76s %20s %24s%n", "como o cliente chega à região", "falhas", "99% indo para a B após");
        String[] labels = {"DNS por latência, health check 10 s × 3, TTL 60 s", "idem, 5% dos clientes guardam o DNS por 10 min",
                "DNS com health check 10 s × 3, TTL 300 s", "anycast (mesmo IP, BGP retira a rota em ~10 s, modelo)",
                "cliente conhece as 2 regiões: falhou na A, refaz na B (evita a A por 5 min)"};
        for (int v = 0; v < labels.length; v++) {
            double[] r = globalFailover(v);
            String fails = v == 4 ? "0 (" + fmt((long) r[0]) + " refeitas)" : fmt((long) r[0]);
            System.out.printf("  %-76s %20s %22.0f s%n", labels[v], fails, r[1]);
        }
        System.out.println("  falhas = requisições que foram para a região A depois da queda e voltaram com erro para o usuário");
        System.out.println("  no último caso, as refeitas são a 1ª falha de cada cliente mais uma sonda à A a cada 5 min (500 × 4)");
        System.out.println("  » DNS: detectar (até 30 s) + TTL + clientes que guardam mais. O anycast muda o caminho na rede, sem esperar o cliente.");
        System.out.println("  » O mais rápido é o cliente conhecer as duas regiões e refazer na outra: o usuário vê latência, não erro.");
    }

    /**
     * Modelo do cenário 7, um passo por segundo. Cada cliente perto da A manda 1 requisição/s.
     *  - DNS: o health checker sonda a cada 10 s e tira a A depois de 3 falhas; cada cliente só pergunta de novo quando a
     *    resposta vence (TTL, ou 10 min para os que ignoram o TTL).
     *  - anycast: todos trocam quando a rota é retirada (modelo: 10 s depois da queda).
     *  - cliente com as 2 regiões: na falha, refaz na B e evita a A por 5 min (como um circuit breaker).
     * Devolve {falhas (ou tentativas refeitas, no último caso), segundos até 99% das requisições irem para a B}.
     */
    static double[] globalFailover(int variant) {
        Random rnd = new Random(71);
        int n = 500;
        double failAt = 60 * SEC, end = 20 * MIN;
        double ttl = variant == 2 ? 300 * SEC : 60 * SEC;
        double probePhase = rnd.nextDouble() * 10 * SEC;
        double firstProbe = failAt + ((probePhase - failAt) % (10 * SEC) + 10 * SEC) % (10 * SEC);
        double dnsRemoved = firstProbe + 2 * 10 * SEC;            // 3 sondas seguidas falhando
        double anycastWithdrawn = failAt + 10 * SEC;
        double[] cacheFor = new double[n], resolvedAt = new double[n], avoidUntil = new double[n], firstFail = new double[n];
        java.util.Arrays.fill(firstFail, -1);
        boolean[] cachedA = new boolean[n];
        for (int c = 0; c < n; c++) {
            cacheFor[c] = (variant == 1 && rnd.nextDouble() < 0.05) ? 10 * MIN : ttl;
            resolvedAt[c] = -rnd.nextDouble() * cacheFor[c];
            cachedA[c] = true;
        }
        long bad = 0;
        double lastAbove = 0;
        for (double t = 0; t < end; t += SEC) {
            int toA = 0;
            for (int c = 0; c < n; c++) {
                double now = t + rnd.nextDouble() * SEC;
                boolean a;
                if (variant == 3) a = now < anycastWithdrawn;
                else if (variant == 4) a = now >= avoidUntil[c];
                else {
                    if (now - resolvedAt[c] >= cacheFor[c]) {
                        resolvedAt[c] = now;
                        cachedA[c] = now < dnsRemoved;
                    }
                    a = cachedA[c];
                }
                if (a && now >= failAt) {
                    bad++;
                    toA++;
                    if (variant == 4) {
                        avoidUntil[c] = now + 5 * MIN;
                        if (firstFail[c] < 0) firstFail[c] = now;
                    }
                }
            }
            if (t >= failAt && toA > 0.01 * n) lastAbove = t + SEC;
        }
        if (variant == 4) {                                   // cada cliente troca na primeira falha; as sondas a cada 5 min não contam
            double[] sw = firstFail.clone();
            java.util.Arrays.sort(sw);
            return new double[]{bad, Math.ceil((sw[(int) Math.ceil(n * 0.99) - 1] - failAt) / SEC)};
        }
        return new double[]{bad, (lastAbove - failAt) / SEC};
    }

    // ---------- helpers ----------

    static double lastFailureAfter(Fleet f, double from) {
        double last = 0;
        for (var e : f.buckets.entrySet()) {
            if (e.getValue()[1] > 0) last = Math.max(last, (e.getKey() + 1) * f.bucketMs - from);
        }
        return last;
    }

    /** Primeiro instante depois do qual nenhuma janela tem mais que {@code maxRate} de falhas. */
    static double settledAfter(Fleet f, double from, double maxRate) {
        int lastBad = -1;
        for (var e : f.buckets.entrySet()) {
            long[] b = e.getValue();
            if (b[0] > 0 && (double) b[1] / b[0] > maxRate) lastBad = Math.max(lastBad, e.getKey());
        }
        return lastBad < 0 ? 0 : (lastBad + 1) * f.bucketMs - from;
    }

    static String pct(double x) {
        return String.format("%.2f%%", 100 * x);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
