package systemdesign.caching.cachecluster;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.consistenthashing.ConsistentHashRing;

/**
 * Exemplo 78: cluster de cache distribuído. Oito nós com LRU na frente de um banco que aguenta
 * 15 mil consultas/s, 100 mil pedidos/s com popularidade Zipf. Quem decide o destino é o cliente.
 */
public final class CacheClusterDemo {

    private CacheClusterDemo() {
    }

    static final int K = 1_000_000;

    public static void main(String[] args) {
        roteamento();
        chaveQuente();
        perdaDeNo();
        novoNo();
        aquecimento();
        memoria();
        stampede();
        replicacao();
        conexoes();
    }

    /** Anel com 160 vnodes por nó (ketama), incluindo as cópias da chave quente. */
    static int[] ringOwners(Cluster.Params p, int nodes, int... removed) {
        ConsistentHashRing ring = Routing.ring(nodes, 160);
        for (int r : removed) ring.removeNode("n" + r);
        return Routing.owners(ring, p.keys + p.hotCopies, id -> Cluster.name(p, id));
    }

    /** Cluster já aquecido: as 400 mil chaves mais populares carregadas, o que cabe em 8 × 50 mil. */
    static Cluster warm(Cluster.Params p, int[] owner) {
        Cluster c = new Cluster(p, owner);
        c.preloadTop(p.nodes * p.memPerNode);
        return c;
    }

    static String ms(double x) {
        return String.format("%7.1f ms", x);
    }

    static String pct(double x) {
        return String.format("%6.2f%%", 100 * x);
    }

    // 1 -----------------------------------------------------------------------------------------
    static void roteamento() {
        title("1. Roteamento: quem guarda cada chave, e quanto do tráfego cai em cada nó");
        Zipf z = new Zipf(K, 0.99);
        System.out.printf("1 milhão de chaves, 8 nós, Zipf s = 0,99: a chave nº 1 leva %s do tráfego, as 100 primeiras %s, as 10 mil primeiras %s.%n",
                pct(z.top(1)).trim(), pct(z.top(100)).trim(), pct(z.top(10_000)).trim());
        System.out.println("max/média de chaves por nó mede o hash; max/média de carga mede o hash + a popularidade.");
        System.out.println();
        System.out.println("roteamento                     chaves max/média   carga max/média   carga c/ chave viral (15%)");
        row("hash % 8", Routing.modulo(K, 8), z);
        for (int v : new int[] {1, 40, 160}) row("anel, " + v + " vnode" + (v > 1 ? "s" : "") + " por nó", Routing.owners(Routing.ring(8, v), K), z);
        row("16.384 slots (Redis Cluster)", Routing.owners(Routing.slotsOfKeys(K), Routing.slotTable(8)), z);
        System.out.println();
        System.out.printf("Slot de \"user:1000\" = %d; \"{user:1000}:perfil\" e \"{user:1000}:pedidos\" = %d e %d (hash tag: mesmo slot, permite MGET/transação).%n",
                Routing.slot("user:1000"), Routing.slot("{user:1000}:perfil"), Routing.slot("{user:1000}:pedidos"));
    }

    static void row(String name, int[] owner, Zipf z) {
        int nodes = 8;
        long[] keys = new long[nodes];
        double[] load = new double[nodes];
        for (int id = 0; id < K; id++) {
            keys[owner[id]]++;
            load[owner[id]] += z.p(id);
        }
        long maxK = 0;
        double maxL = 0;
        for (int n = 0; n < nodes; n++) {
            maxK = Math.max(maxK, keys[n]);
            maxL = Math.max(maxL, load[n]);
        }
        int hotOwner = owner[500_000];
        double maxHot = 0;
        for (int n = 0; n < nodes; n++) maxHot = Math.max(maxHot, load[n] * 0.85 + (n == hotOwner ? 0.15 : 0));
        System.out.printf("%-30s %10.3f %17.3f %18.3f%n", name, maxK / (K / 8.0), maxL * nodes, maxHot * nodes);
    }

    // 2 -----------------------------------------------------------------------------------------
    static void chaveQuente() {
        title("2. Chave viral: um nó saturado e três respostas");
        System.out.println("Aos 10 s, user:500000 (até então fria) passa a receber 15% de todos os pedidos. Capacidade de cada nó: 25 mil ops/s.");
        System.out.println("Detecção: Count-Min (4 × 1024) em cada um dos 500 clientes, janela de 1 s; quente = mais de 1% dos pedidos da janela e ≥ 20.");
        System.out.println("Medido de 12 s a 30 s.");
        System.out.println();
        System.out.println("configuração                       nó mais cheio  max/média  utilização   erros   p99        acerto");
        Cluster.Params p = new Cluster.Params();
        int[] owner = ringOwners(p, 8);
        String[] names = {"sem chave viral", "viral, nada feito", "viral + 8 cópias com sufixo", "viral + L1 de 1 s no cliente"};
        for (int v = 0; v < 4; v++) {
            Cluster c = warm(p, owner);
            if (v > 0) c.at(10_000, () -> c.hotShare = 0.15);
            if (v >= 2) {
                c.detector = new HotKeyDetector(p.clients, 1024, 0.01, 20);
                c.hotMode = v == 2 ? Cluster.HotMode.REPLICAS : Cluster.HotMode.L1;
            }
            c.run(30_000);
            long maxNode = 0;
            double ratio = 0;
            for (int s = 12; s < 30; s++) {
                maxNode = Math.max(maxNode, c.secs.get(s).maxNode());
                ratio += c.secs.get(s).maxOverAvg(8) / 18;
            }
            System.out.printf("%-34s %8d/s %9.2f %10s %8d %s %s%n", names[v], maxNode, ratio, pct(maxNode / p.nodeCapacity),
                    c.errSum(12, 30), ms(c.p99(12, 30)), pct(c.hitRate(12, 30)));
            if (v >= 2) {
                int[] f = c.detector.flaggedBy.get(p.hotKey);
                int natural = 0, falsePos = 0;
                for (var e : c.detector.flaggedBy.entrySet()) {
                    if (e.getKey() == p.hotKey) continue;
                    natural++;
                    if (c.zipf.p(e.getKey()) * 0.85 < 0.01) falsePos++;
                }
                System.out.printf("   detecção: metade dos clientes marcou a chave viral %d ms depois do início; outras %d chaves marcadas (%d abaixo de 1%%: falso positivo); %d bytes por cliente%n",
                        f == null || f[2] < 0 ? -1 : f[2] - 10_000, natural, falsePos, c.detector.bytesPerClient());
                if (v == 3) System.out.printf("   L1: %s dos pedidos respondidos no próprio cliente; o valor pode ter até 1 s de idade%n", pct((double) c.l1Total / c.reqTotal).trim());
            }
        }
        System.out.println("As cópias espalham a chave viral por 8 nós (cada escrita tem de apagar as 8). O L1 tira a chave do cluster: cada cliente busca no máximo 1×/s.");
    }

    // 3 -----------------------------------------------------------------------------------------
    static void perdaDeNo() {
        title("3. Um nó morre aos 20 s: as chaves dele viram miss, ou a réplica assume");
        System.out.println("Enquanto o nó não é dado como morto, os pedidos dele vão direto ao banco (cache com erro = miss). Banco: 15 mil consultas/s.");
        System.out.println();
        System.out.println("configuração                             pico no banco   consultas extras   erros     p99 20–60 s   acerto 50–60 s");
        Cluster.Params p = new Cluster.Params();
        int[] owner = ringOwners(p, 8);
        int[] without3 = ringOwners(p, 8, 3);
        long baseline = 0;
        for (int v = 0; v < 4; v++) {
            Cluster c = warm(p, owner);
            String name;
            switch (v) {
                case 0 -> name = "nenhuma falha";
                case 1 -> {
                    name = "sem réplica: anel remapeia (2 s)";
                    c.at(20_000, () -> c.down[3] = true);
                    c.at(22_000, () -> {
                        c.reroute(without3, false);
                        c.clear(3);
                        c.down[3] = false;
                    });
                }
                case 2 -> {
                    name = "réplica assume em 2 s";
                    c.at(20_000, () -> c.down[3] = true);
                    c.at(22_000, () -> c.down[3] = false);
                }
                default -> {
                    name = "réplica assume em 15 s";
                    c.at(20_000, () -> c.down[3] = true);
                    c.at(35_000, () -> c.down[3] = false);
                }
            }
            c.run(60_000);
            long db = c.dbSum(20, 60);
            if (v == 0) baseline = db;
            System.out.printf("%-40s %10d/s %16d %10d %s %14s%n", name, c.dbPeak(20, 60), db - baseline, c.errSum(20, 60), ms(c.p99(20, 60)), pct(c.hitRate(50, 60)));
        }
        System.out.println("Sem réplica, o cluster fica com 7 × 50 mil chaves de memória: o acerto não volta ao que era.");
    }

    // 4 -----------------------------------------------------------------------------------------
    static void novoNo() {
        title("4. Entra um 9º nó aos 20 s: quantas chaves mudam de dono, e o que isso custa no banco");
        System.out.println("\"movidas\" = fração das chaves (e do tráfego) cujo dono mudou. Com migração, a entrada vai junto para o novo nó.");
        System.out.println();
        System.out.println("roteamento                          chaves movidas  tráfego movido  pico no banco   erros   p99 20–60 s  banco 20–30 s vs. sem o 9º");
        Cluster.Params p = new Cluster.Params();
        int ids = p.keys + p.hotCopies;
        java.util.function.IntFunction<String> nm = id -> Cluster.name(p, id);
        int[] slotOf = Routing.slotsOfKeys(ids, nm);
        int[] table8 = Routing.slotTable(8);
        int[][] before = {Routing.modulo(ids, 8, nm), ringOwners(p, 8), Routing.owners(slotOf, table8), ringOwners(p, 8)};
        int[][] after = {Routing.modulo(ids, 9, nm), ringOwners(p, 9), Routing.owners(slotOf, Routing.addNodeToSlots(table8, 8)), ringOwners(p, 9)};
        String[] names = {"hash % 8 → hash % 9", "anel, novo nó frio", "slots + MIGRATE (Redis Cluster)", "anel + copiar as chaves antes"};
        boolean[] migrate = {false, false, true, true};
        Zipf z = new Zipf(p.keys, p.zipf);
        for (int v = 0; v < 4; v++) {
            int[] b = before[v], a = after[v];
            long moved = 0;
            double movedTraffic = 0;
            for (int id = 0; id < p.keys; id++) {
                if (b[id] != a[id]) {
                    moved++;
                    movedTraffic += z.p(id);
                }
            }
            Cluster base = warm(p, b);                        // o mesmo cluster sem o 9º nó, para comparar
            base.run(30_000);
            Cluster c = warm(p, b);
            boolean mig = migrate[v];
            c.at(20_000, () -> {
                c.resize(9);
                c.reroute(a, mig);
            });
            c.run(60_000);
            System.out.printf("%-36s %13s %15s %10d/s %8d %s %16d%n", names[v], pct((double) moved / p.keys), pct(movedTraffic),
                    c.dbPeak(20, 60), c.errSum(20, 60), ms(c.p99(20, 60)), c.dbSum(20, 30) - base.dbSum(20, 30));
        }
        System.out.println("Negativo = menos consultas que sem o 9º nó: com as entradas no lugar, a memória extra só ajuda.");
        System.out.println("Migrar não é de graça: no Redis Cluster o MIGRATE copia chave a chave e bloqueia cada chave durante a cópia.");
    }

    // 5 -----------------------------------------------------------------------------------------
    static void aquecimento() {
        title("5. Cluster novo (ou reiniciado inteiro): encher sob tráfego × aquecer antes");
        System.out.println("O cluster antigo está quente (90% de acerto). O novo começa vazio aos 0 s. Medido de 0 a 60 s.");
        System.out.println();
        System.out.println("estratégia                                   pico no banco   erros      p99 0–60 s   acerto 0–60 s   88% de acerto em");
        Cluster.Params p = new Cluster.Params();
        int[] owner = ringOwners(p, 8);
        Cluster old = warm(p, owner);
        old.run(30_000);
        boolean[] oldHas = old.snapshot();
        String[] names = {"frio, 100% do tráfego de uma vez", "frio, tráfego em rampa 10% → 100% em 60 s", "frio, miss lê do cluster antigo",
            "pré-carregado: 100 mil mais quentes", "pré-carregado: cópia completa (RDB)"};
        for (int v = 0; v < 5; v++) {
            Cluster c = new Cluster(p, owner);
            switch (v) {
                case 1 -> {
                    for (int s = 0; s <= 60; s++) {
                        double f = Math.min(1, 0.1 + 0.9 * s / 60.0);
                        c.at(s * 1000, () -> c.rateFactor = f);
                    }
                }
                case 2 -> c.warmHas = oldHas;
                case 3 -> c.preloadTop(100_000);
                case 4 -> {
                    for (int id = p.keys - 1; id >= 0; id--) if (oldHas[id]) c.store(owner[id], id, 0);
                }
                default -> {
                }
            }
            c.run(90_000);
            int at = c.firstSecondWithHitRate(0, 0.88);
            System.out.printf("%-44s %10d/s %8d %s %15s %16s%n", names[v], c.dbPeak(0, 60), c.errSum(0, 60), ms(c.p99(0, 60)),
                    pct(c.hitRate(0, 60)), at < 0 ? "> 90 s" : at + " s");
            StringBuilder line = new StringBuilder("   banco/s em 0, 2, 4 … 60 s:");
            for (int t = 0; t <= 60; t += 2) line.append(' ').append(c.secs.get(t).db);
            System.out.println(line);
            if (v == 2) System.out.printf("   %d leituras foram ao cluster antigo em vez do banco%n", c.warmTotal);
        }
        System.out.println("Na rampa, o resto do tráfego continua no cluster antigo; o banco só vê os misses do novo.");
        System.out.printf("As 100 mil mais quentes cobrem %s do tráfego: sobram %.0f mil misses/s para um banco de 15 mil/s.%n",
                pct(old.zipf.top(100_000)).trim(), (1 - old.zipf.top(100_000)) * p.rate / 1000);
    }

    // 6 -----------------------------------------------------------------------------------------
    static void memoria() {
        title("6. Memória por nó e evicção: o acerto depende do total, o equilíbrio depende do hash");
        System.out.println("LRU em cada nó, medido de 20 a 40 s, com banco sem limite (para medir só o cache).");
        System.out.println("\"ideal\" = se o cluster guardasse exatamente as chaves mais populares (o que o W-TinyLFU do 76 tenta aproximar).");
        System.out.println();
        System.out.println("memória por nó     total (% das chaves)   acerto LRU   ideal      banco precisa de");
        for (int mem : new int[] {12_500, 25_000, 50_000, 100_000}) {
            Cluster.Params p = new Cluster.Params();
            p.memPerNode = mem;
            p.dbCapacity = 1e9;
            Cluster c = warm(p, ringOwners(p, 8));
            c.run(40_000);
            System.out.printf("%9d chaves %14s %16s %10s %12d/s%n", mem, pct(8.0 * mem / p.keys), pct(c.hitRate(20, 40)), pct(c.zipf.top(8 * mem)), c.dbSum(20, 40) / 20);
        }
        System.out.println();
        System.out.println("mesma memória (50 mil por nó), roteamentos diferentes: acerto por nó");
        Cluster.Params p = new Cluster.Params();
        p.dbCapacity = 1e9;
        for (int vnodes : new int[] {1, 160}) {
            ConsistentHashRing ring = Routing.ring(8, vnodes);
            int[] owner = Routing.owners(ring, p.keys + p.hotCopies, id -> Cluster.name(p, id));
            long[] keys = new long[8];
            for (int id = 0; id < p.keys; id++) keys[owner[id]]++;
            Cluster c = warm(p, owner);
            c.at(20_000, () -> c.measureNodes = true);
            c.run(40_000);
            double lo = 1, hi = 0;
            int loN = 0;
            for (int n = 0; n < 8; n++) {
                double h = (double) c.nodeHit[n] / c.nodeReq[n];
                if (h < lo) {
                    lo = h;
                    loN = n;
                }
                hi = Math.max(hi, h);
            }
            System.out.printf("  anel com %3d vnode(s): acerto por nó de %s a %s; o pior nó é dono de %s das chaves; acerto total %s%n",
                    vnodes, pct(lo).trim(), pct(hi).trim(), pct(keys[loN] / (double) p.keys).trim(), pct(c.hitRate(20, 40)).trim());
        }
    }

    // 7 -----------------------------------------------------------------------------------------
    static void stampede() {
        title("7. Todas as chaves com o mesmo TTL: expiram juntas e o banco leva a pancada");
        System.out.println("As 400 mil chaves foram carregadas aos 0 s (dump, aquecimento) com TTL de 120 s. Medido de 60 a 200 s.");
        System.out.println();
        System.out.println("TTL                                    pico no banco   s saturado   erros    p99 60–200 s   misses duplicados");
        double[] jitter = {0, 0.10, 0.30, 0, 0.10};
        boolean[] coalesce = {false, false, false, true, true};
        String[] names = {"120 s fixo", "120 s ± 10%", "120 s ± 30%", "120 s fixo + coalescência", "120 s ± 10% + coalescência"};
        for (int v = 0; v < 5; v++) {
            Cluster.Params p = new Cluster.Params();
            p.ttlMs = 120_000;
            p.ttlJitter = jitter[v];
            p.coalesce = coalesce[v];
            Cluster c = warm(p, ringOwners(p, 8));
            c.run(200_000);
            long dup = 0;
            int saturated = 0;
            for (int s = 60; s < 200; s++) {
                dup += c.secs.get(s).dup;
                if (c.secs.get(s).db >= 0.99 * p.dbCapacity) saturated++;
            }
            System.out.printf("%-38s %10d/s %12d %8d %s %16d%n", names[v], c.dbPeak(60, 200), saturated, c.errSum(60, 200), ms(c.p99(60, 200)), dup);
        }
        System.out.println("Duplicado = outro cliente errou a mesma chave enquanto a primeira busca ainda estava no banco.");
    }

    // 8 -----------------------------------------------------------------------------------------
    static void replicacao() {
        title("8. Replicação assíncrona: o que a réplica não recebeu antes do failover");
        System.out.println("Um shard recebe 2.000 escritas/s (30% são DEL de invalidação). O primário cai num instante aleatório; 1.000 quedas por linha.");
        System.out.println("Perdida = escrita confirmada ao cliente que ainda não tinha chegado à réplica promovida.");
        System.out.println();
        System.out.println("atraso médio da réplica      escritas perdidas por queda   DEL perdidos (chave fica velha até o TTL)");
        java.util.SplittableRandom rnd = new java.util.SplittableRandom(7);
        for (double lag : new double[] {1, 10, 100, 1000}) {
            long lost = 0, lostDel = 0;
            int crashes = 1000;
            for (int k = 0; k < crashes; k++) {
                double crash = 10_000;                       // olha os 10 s anteriores à queda
                double t = 0;
                while (true) {
                    t += -Math.log(1 - rnd.nextDouble()) * 1000.0 / 2000;
                    if (t >= crash) break;
                    double arrives = t + 0.2 - Math.log(1 - rnd.nextDouble()) * lag;
                    if (arrives > crash) {
                        lost++;
                        if (rnd.nextDouble() < 0.3) lostDel++;
                    }
                }
            }
            System.out.printf("%8.0f ms %28.1f %30.1f%n", lag, (double) lost / crashes, (double) lostDel / crashes);
        }
        System.out.println("Com WAIT 1 (esperar 1 réplica confirmar) nada confirmado se perde, ao custo de um ida-e-volta por escrita.");
    }

    // 9 -----------------------------------------------------------------------------------------
    static void conexoes() {
        title("9. Conexões: cada cliente fala com cada nó, a menos que haja um proxy no meio");
        System.out.println("1.000 servidores de aplicação × 16 processos = 16.000 clientes; 1 conexão por par (cliente, nó).");
        System.out.println();
        System.out.println("nós    direto: conexões por nó   proxy em cada host: por nó   pool de 40 proxies: por nó   total direto");
        int hosts = 1000, procs = 16, proxies = 40;
        for (int nodes : new int[] {8, 64, 512}) {
            long direct = (long) hosts * procs;
            System.out.printf("%4d %25d %30d %28d %14d%n", nodes, direct, hosts, proxies, direct * nodes);
        }
        System.out.println("O proxy (twemproxy, mcrouter) também agrega pedidos e esconde a topologia, mas acrescenta um salto de rede.");
    }
}
