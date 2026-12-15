package systemdesign.partitioning.coordination;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.coordination.CoordinationService.CoordinationException;
import systemdesign.partitioning.coordination.CoordinationService.Session;
import systemdesign.partitioning.coordination.Recipes.Candidate;
import systemdesign.partitioning.coordination.Recipes.Storage;
import systemdesign.partitioning.coordination.Recipes.Style;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo de um serviço de coordenação no estilo ZooKeeper em 7 cenários.
 * Acompanhe a saída junto com docs/partitioning/48-coordination-service.html.
 */
public class CoordinationDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_primitives();
        scenario2_election();
        scenario3_lockAndPause();
        scenario4_configWatches();
        scenario5_membership();
        scenario6_staleReads();
        scenario7_notAQueue();
    }

    /** Árvore, versões, escrita condicional, efêmeros, sequenciais e zxid. */
    static void scenario1_primitives() {
        title("Cenário 1 — As primitivas: znodes, versões, efêmeros, sequenciais e watches");
        Clock clock = new Clock();
        CoordinationService zk = new CoordinationService(clock, 0, 1);
        Session admin = zk.connect("admin", 10_000);
        Session w1 = zk.connect("worker-1", 3_000);
        zk.create(admin, "/app", "", false, false);
        zk.create(admin, "/app/config", "pool=10", false, false);
        zk.create(admin, "/app/workers", "", false, false);
        String e1 = zk.create(w1, "/app/workers/w-", "10.0.0.7:8080", true, true);
        String e2 = zk.create(admin, "/app/workers/w-", "10.0.0.8:8080", true, true);
        System.out.println("  árvore depois de 5 escritas (cada uma recebe o próximo zxid):");
        printTree(zk);
        System.out.printf("  nós sequenciais: o servidor escolheu os nomes %s e %s%n", e1.substring(13), e2.substring(13));

        ZkTree.Znode seenByA = zk.get("/app/config", null), seenByB = zk.get("/app/config", null);
        System.out.printf("  A e B leem /app/config na versão %d (\"%s\")%n", seenByA.version, seenByA.data);
        zk.setData("/app/config", "pool=20", seenByA.version);
        System.out.println("  A grava pool=20 esperando a versão 0 → OK, versão 1");
        try {
            zk.setData("/app/config", "pool=5", seenByB.version);
        } catch (CoordinationException ex) {
            System.out.println("  B grava pool=5 esperando a versão 0 → " + ex.getMessage() + " (B relê e decide de novo)");
        }

        List<String> fired = new ArrayList<>();
        zk.get("/app/config", ev -> fired.add(ev.type() + " " + ev.path()));
        zk.setData("/app/config", "pool=30", -1);
        zk.setData("/app/config", "pool=40", -1);
        clock.runUntil(clock.now() + 10);
        System.out.printf("  um watch, duas mudanças → %d notificação: %s (o watch dispara uma vez e some)%n", fired.size(), fired);

        System.out.printf("  worker-1 para de mandar ping (timeout 3 s). Em t=%,d ms o nó %s ainda existe: %s%n",
                clock.now(), e1.substring(13), zk.peek(e1) != null);
        clock.runUntil(4_000);
        System.out.printf("  t=4.000 ms: sessão expirada (%d expiração); %s existe? %s · %s continua: %s%n",
                zk.expirations, e1.substring(13), zk.peek(e1) != null, e2.substring(13), zk.peek(e2) != null);
        System.out.println("  » O nó efêmero é a 'presença' do processo: some sozinho quando ele para de dar sinal.");
    }

    /** Eleição: todos observam a lista (manada) × cada um observa o anterior. */
    static void scenario2_election() {
        title("Cenário 2 — Eleição de líder com 50 candidatos: efeito manada × cada um observa o anterior");
        System.out.printf("  %-26s %14s %14s %16s %18s %16s%n", "", "notif. entrar", "notif./falha", "leituras/falha", "troca de líder", "falha no meio");
        for (Style style : Style.values()) {
            Clock clock = new Clock();
            CoordinationService zk = new CoordinationService(clock, 0, 2);
            zk.create(null, "/election", "", false, false);
            List<Candidate> cs = new ArrayList<>();
            Map<Candidate, boolean[]> alive = new HashMap<>();
            for (int i = 0; i < 50; i++) {
                Candidate c = new Candidate("srv-" + i, "/election", style, zk, 3_000);
                boolean[] up = {true};
                alive.put(c, up);
                Recipes.keepAlive(clock, c.session, () -> up[0]);
                cs.add(c);
            }
            long[] elected = new long[1];
            for (Candidate c : cs) c.onLeader = () -> elected[0] = clock.now();
            for (Candidate c : cs) {
                c.join();
                clock.runUntil(clock.now() + 20);
            }
            clock.runUntil(clock.now() + 100);
            long joinNotif = zk.notifications;

            long notif = 0, reads = 0, failover = 0;
            int failures = 10;
            Random offsets = new Random(22);
            for (int k = 0; k < failures; k++) {
                Candidate leader = cs.stream().filter(c -> c.leader && !c.session.expired).findFirst().orElseThrow();
                clock.runUntil(clock.now() + offsets.nextInt(1_000));   // o crash cai em qualquer ponto entre dois pings
                long n0 = zk.notifications, r0 = zk.reads;
                long crashAt = clock.now();
                alive.get(leader)[0] = false;                       // o processo morre: param os pings
                clock.runUntil(crashAt + 10_000);
                notif += zk.notifications - n0;
                reads += zk.reads - r0;
                failover += elected[0] - crashAt;
            }
            // falha de um candidato que não é o líder
            List<Candidate> waiting = cs.stream().filter(c -> !c.leader && !c.session.expired).toList();
            Candidate middle = waiting.get(waiting.size() / 2);
            long n0 = zk.notifications;
            alive.get(middle)[0] = false;
            clock.runUntil(clock.now() + 10_000);
            long middleNotif = zk.notifications - n0;
            System.out.printf("  %-26s %14d %14.1f %16.1f %15.2f s %16d%n",
                    style == Style.HERD ? "todos observam a lista" : "cada um observa o anterior",
                    joinNotif, (double) notif / failures, (double) reads / failures, failover / 1000.0 / failures, middleNotif);
        }
        System.out.println("  troca de líder = do crash até o novo líder assumir (média de 10 crashes em instantes sorteados; sessão de 3 s, ping a cada 1 s)");
        System.out.println("  » Com a manada, cada morte acorda todos os que esperam, e todos releem a lista ao mesmo tempo.");
        System.out.println("  » Na corrente, só o próximo da fila acorda. O tempo de troca é o mesmo nas duas: quem decide é o timeout da sessão.");
    }

    /** O dono do lock pausa (GC) mais que o timeout: a sessão expira, outro pega o lock, e o primeiro não sabe. */
    static void scenario3_lockAndPause() {
        title("Cenário 3 — Lock com pausa de GC de 5 s (sessão de 2 s): o fencing token salva o recurso");
        for (boolean fencing : new boolean[]{false, true}) {
            Clock clock = new Clock();
            CoordinationService zk = new CoordinationService(clock, 0, 3);
            zk.create(null, "/locks", "", false, false);
            zk.create(null, "/locks/pedido-42", "", false, false);
            Storage storage = new Storage(fencing);
            long[] pausedUntil = {-1};
            boolean[] aBelieves = {false};
            long[] aLearned = {-1};
            Candidate a = new Candidate("A", "/locks/pedido-42", Style.CHAIN, zk, 2_000);
            Candidate b = new Candidate("B", "/locks/pedido-42", Style.CHAIN, zk, 2_000);
            Recipes.keepAlive(clock, a.session, () -> clock.now() >= pausedUntil[0]);
            Recipes.keepAlive(clock, b.session, () -> true);
            a.onLeader = () -> aBelieves[0] = true;
            b.onLeader = () -> { };
            a.join();
            b.join();
            // cada dono escreve no recurso a cada 500 ms, enquanto acha que tem o lock
            writer(clock, "A", () -> aBelieves[0] && clock.now() >= pausedUntil[0], () -> a.token, storage, pausedUntil);
            writer(clock, "B", () -> b.leader, () -> b.token, storage, new long[]{-1});
            long[] expiredAt = {-1};
            a.session.onExpired = () -> expiredAt[0] = clock.now();
            clock.runUntil(1_000);
            pausedUntil[0] = 6_000;                                  // GC: A congela de 1 s a 6 s
            // ao acordar, A faz a escrita da vez (ainda acha que tem o lock); o cliente só descobre que a sessão
            // morreu no primeiro contato com o servidor, 10 ms depois
            clock.at(6_005, () -> { aBelieves[0] = false; aLearned[0] = clock.now() + 5; });
            clock.runUntil(8_000);
            System.out.printf("  %s fencing:%n", fencing ? "COM" : "SEM");
            for (String h : storage.history) System.out.println("    " + h);
            long bFirst = storage.history.stream().filter(h -> h.contains(" B ")).findFirst().map(h -> Long.parseLong(h.substring(2, 7).trim())).orElse(-1L);
            long aStale = storage.history.stream().filter(h -> h.contains(" A (") && h.contains("gravou")
                    && Long.parseLong(h.substring(2, 7).trim()) > bFirst).count();
            System.out.printf("    a sessão de A expirou no servidor em t=%,d ms; B ganhou o lock e escreveu a partir de t=%,d ms (token %d > %d de A)%n",
                    expiredAt[0], bFirst, b.token, a.token);
            System.out.printf("    escrita velha de A aceita: %d · valor final no recurso: \"%s\" · A descobre que perdeu a sessão em t=%,d ms%n",
                    aStale, storage.value, aLearned[0]);
        }
        System.out.println("  » Do ponto de vista de A, nada aconteceu: ele dormiu e acordou dono do lock. A sessão expirou no servidor.");
        System.out.println("  » O token é o czxid do nó do lock: cresce a cada dono novo. O recurso recusa token menor (exemplo 12).");
    }

    private static void writer(Clock clock, String who, java.util.function.BooleanSupplier holds, java.util.function.LongSupplier token,
                               Storage s, long[] pausedUntil) {
        clock.after(500, () -> {
            if (holds.getAsBoolean()) s.write(who, token.getAsLong(), who + "-" + clock.now(), clock.now());
            if (clock.now() < 7_500) writer(clock, who, holds, token, s, pausedUntil);
        });
    }

    /** 200 servidores observam a configuração; 10 mudanças, algumas em rajada. */
    static void scenario4_configWatches() {
        title("Cenário 4 — Configuração dinâmica: 200 servidores observam /config/app, 10 mudanças (3 rajadas)");
        Clock clock = new Clock();
        CoordinationService zk = new CoordinationService(clock, 0, 4);
        zk.create(null, "/config", "", false, false);
        zk.create(null, "/config/app", "v0", false, false);
        Random rnd = new Random(44);
        int servers = 200;
        int[] seenVersion = new int[servers];
        int[] versionsSeen = new int[servers];
        long[] gotFinal = new long[servers];
        java.util.Arrays.fill(gotFinal, -1);
        long[] finalWriteAt = {-1};
        for (int i = 0; i < servers; i++) {
            int id = i;
            Runnable[] watchAndRead = new Runnable[1];
            watchAndRead[0] = () -> {
                ZkTree.Znode z = zk.get("/config/app", ev -> clock.after(1 + rnd.nextInt(20), watchAndRead[0]));   // relê e re-registra
                if (z.version != seenVersion[id]) versionsSeen[id]++;
                seenVersion[id] = z.version;
                if (z.version == 10 && gotFinal[id] < 0) gotFinal[id] = clock.now();
            };
            watchAndRead[0].run();
        }
        long[] times = {1_000, 1_003, 1_006, 2_000, 3_000, 3_002, 3_004, 3_006, 4_000, 4_001};
        for (int k = 0; k < times.length; k++) {
            int v = k + 1;
            clock.at(times[k], () -> {
                zk.setData("/config/app", "v" + v, -1);
                if (v == 10) finalWriteAt[0] = clock.now();
            });
        }
        clock.runUntil(6_000);
        List<Long> lag = new ArrayList<>();
        for (long g : gotFinal) lag.add(g - finalWriteAt[0]);
        Collections.sort(lag);
        int minSeen = java.util.Arrays.stream(versionsSeen).min().orElse(0), maxSeen = java.util.Arrays.stream(versionsSeen).max().orElse(0);
        long allFinal = java.util.Arrays.stream(seenVersion).filter(v -> v == 10).count();
        System.out.printf("  notificações entregues: %,d (200 servidores × 10 mudanças seriam %,d)%n", zk.notifications, servers * 10);
        System.out.printf("  versões diferentes que cada servidor chegou a ver: de %d a %d, de 10 mudanças%n", minSeen, maxSeen);
        System.out.printf("  servidores na versão final: %d de %d · tempo até ver a versão final: p50 %d ms, p99 %d ms%n",
                allFinal, servers, lag.get(lag.size() / 2), lag.get((int) (lag.size() * 0.99)));
        System.out.println("  » O watch diz \"mudou, venha ler\", não \"mudou para X\". Mudanças que chegam antes de o servidor");
        System.out.println("    reler e registrar de novo se juntam numa só: ninguém recebe todas, mas todos terminam na última.");
    }

    /** Membros de um grupo com nós efêmeros: timeout da sessão × detectar crash × acusar quem só pausou. */
    static void scenario5_membership() {
        title("Cenário 5 — Membership: 20 workers, 30 min, 6 crashes e pausas de GC; qual timeout de sessão?");
        System.out.printf("  %-16s %22s %24s%n", "timeout", "detecção (mín–máx)", "sessões perdidas em GC");
        for (long timeout : new long[]{2_000, 6_000, 20_000}) {
            Clock clock = new Clock();
            CoordinationService zk = new CoordinationService(clock, 0, 5);
            zk.create(null, "/workers", "", false, false);
            Random rnd = new Random(55);
            int n = 20;
            long[] pausedUntil = new long[n], crashedAt = new long[n];
            Session[] sess = new Session[n];
            java.util.Arrays.fill(crashedAt, -1);
            List<Long> detection = new ArrayList<>();
            int[] falseExp = {0};
            for (int i = 0; i < n; i++) register(clock, zk, i, timeout, sess, pausedUntil, crashedAt, detection, falseExp);
            // pausas de GC: em média uma a cada 2 min por worker; 70% curtas, 25% médias, 5% longas
            for (int i = 0; i < n; i++) {
                long t = 0;
                while (true) {
                    t += (long) (-Math.log(1 - rnd.nextDouble()) * 120_000);
                    if (t > 1_800_000) break;
                    double r = rnd.nextDouble();
                    long d = r < 0.70 ? 50 + rnd.nextInt(250) : r < 0.95 ? 500 + rnd.nextInt(1_500) : 3_000 + rnd.nextInt(7_000);
                    int id = i;
                    long at = t;
                    clock.at(at, () -> pausedUntil[id] = Math.max(pausedUntil[id], at + d));
                }
            }
            // 6 crashes de verdade, em horários sorteados
            for (int k = 0; k < 6; k++) {
                int id = rnd.nextInt(n);
                long at = 120_000 + rnd.nextInt(1_500_000);
                clock.at(at, () -> { if (crashedAt[id] < 0) crashedAt[id] = at; });
            }
            clock.runUntil(1_800_000);
            Collections.sort(detection);
            System.out.printf("  %-16s %14.2f–%.2f s %24d%n", (timeout / 1000) + " s", detection.get(0) / 1000.0,
                    detection.get(detection.size() - 1) / 1000.0, falseExp[0]);
        }
        System.out.println("  detecção = do crash até o nó efêmero sumir (entre 2/3 do timeout e o timeout, pelos pings a cada timeout/3)");
        System.out.println("  » É o mesmo dilema do exemplo 19: timeout curto detecta rápido e derruba quem só pausou.");
        System.out.println("  » O Kafka com ZooKeeper usava 6 s (zookeeper.session.timeout.ms; 18 s nas versões mais novas).");
    }

    private static void register(Clock clock, CoordinationService zk, int id, long timeout, Session[] sess, long[] pausedUntil,
                                 long[] crashedAt, List<Long> detection, int[] falseExp) {
        Session s = zk.connect("w-" + id, timeout);
        sess[id] = s;
        String node = zk.create(s, "/workers/w-" + id, "host-" + id, true, false);
        Recipes.keepAlive(clock, s, () -> crashedAt[id] < 0 && clock.now() >= pausedUntil[id]);
        s.onExpired = () -> {
            if (crashedAt[id] >= 0) {
                detection.add(clock.now() - crashedAt[id]);
            } else {
                falseExp[0]++;                                         // estava vivo, só pausado
                long back = Math.max(clock.now(), pausedUntil[id]) + 10;
                clock.at(back, () -> { if (crashedAt[id] < 0) register(clock, zk, id, timeout, sess, pausedUntil, crashedAt, detection, falseExp); });
            }
        };
        if (node == null) throw new IllegalStateException();
    }

    /** Leituras de seguidor podem estar atrás; sync resolve. */
    static void scenario6_staleReads() {
        title("Cenário 6 — Leituras de seguidor: A grava pelo seguidor 1 e avisa B, que lê no seguidor 2");
        Clock clock = new Clock();
        CoordinationService zk = new CoordinationService(clock, 2, 6);
        Random rnd = new Random(66);
        zk.followerLag = () -> (long) (-Math.log(1 - rnd.nextDouble()) * 15) + (rnd.nextDouble() < 0.05 ? 300 : 0);
        zk.create(null, "/flag", "0", false, false);
        int trials = 1_000, stale = 0, staleOwn = 0, staleAfterSync = 0;
        List<Long> syncCost = new ArrayList<>();
        for (int i = 1; i <= trials; i++) {
            clock.runUntil(i * 1_000L);
            zk.setData("/flag", String.valueOf(i), -1);
            long ackToA = zk.syncDelay(0);                             // A só recebe o OK quando o seguidor dele aplicou
            clock.runUntil(clock.now() + ackToA);
            if (!String.valueOf(i).equals(zk.readFromFollower(0, "/flag").data)) staleOwn++;
            clock.runUntil(clock.now() + 1);                           // A avisa B por fora (1 ms)
            if (!String.valueOf(i).equals(zk.readFromFollower(1, "/flag").data)) stale++;
            long wait = zk.syncDelay(1);
            syncCost.add(wait);
            clock.runUntil(clock.now() + wait);
            if (!String.valueOf(i).equals(zk.readFromFollower(1, "/flag").data)) staleAfterSync++;
        }
        Collections.sort(syncCost);
        System.out.printf("  A relê no próprio seguidor depois do OK: %d leituras velhas de %,d%n", staleOwn, trials);
        System.out.printf("  B lê no seguidor 2 logo depois do aviso: %d leituras velhas de %,d (%.1f%%)%n", stale, trials, 100.0 * stale / trials);
        System.out.printf("  B faz sync() antes de ler: %d leituras velhas · espera média %.1f ms, p99 %d ms%n", staleAfterSync,
                syncCost.stream().mapToLong(Long::longValue).average().orElse(0), syncCost.get((int) (syncCost.size() * 0.99)));
        System.out.println("  » Cada sessão vê as próprias escritas e tudo em ordem; sessões diferentes, em seguidores diferentes, não.");
        System.out.println("  » Se o aviso viaja por fora do serviço (uma fila, um HTTP), quem lê precisa de sync() antes.");
    }

    /** Usar como fila: cada item novo acorda todos os consumidores. */
    static void scenario7_notAQueue() {
        title("Cenário 7 — Não é uma fila: 1.000 itens em /queue, 50 consumidores observando os filhos");
        Clock clock = new Clock();
        CoordinationService zk = new CoordinationService(clock, 0, 7);
        zk.create(null, "/queue", "", false, false);
        int consumers = 50;
        Random rnd = new Random(77);
        long[] listed = {0}, conflicts = {0}, done = {0};
        for (int c = 0; c < consumers; c++) {
            Runnable[] loop = new Runnable[1];
            loop[0] = () -> {
                List<String> items = zk.children("/queue", ev -> loop[0].run());
                listed[0] += items.size();
                if (!items.isEmpty()) {
                    String first = items.get(0);
                    clock.after(1 + rnd.nextInt(4), () -> {             // remover é outra ida ao servidor
                        try {
                            zk.delete("/queue/" + first, -1);
                            done[0]++;
                        } catch (CoordinationException e) {
                            conflicts[0]++;                            // outro consumidor pegou primeiro
                        }
                    });
                }
            };
            loop[0].run();
        }
        for (int i = 0; i < 1_000; i++) clock.at(i * 20L, () -> zk.create(null, "/queue/item-", "job", false, true));
        clock.runUntil(30_000);
        System.out.printf("  itens processados: %,d · notificações: %,d · nomes lidos em listagens: %,d · remoções que perderam a corrida: %,d%n",
                done[0], zk.notifications, listed[0], conflicts[0]);
        System.out.printf("  escritas no serviço: %,d (cada item = 1 criação + 1 remoção, e cada uma passa pelo líder e pela maioria)%n", zk.writes);
        System.out.println("  » Cada criação e cada remoção acordam os 50; para cada item, 49 tentam remover e perdem. Para fila, use uma fila (exemplos 13 e 22).");
        System.out.println("  » Também não é banco: a árvore inteira fica na memória de cada servidor, e um nó tem limite de ~1 MB.");
    }

    private static void printTree(CoordinationService zk) {
        zk.snapshot().forEach((p, z) -> {
            if (p.equals("/")) return;
            int depth = (int) p.chars().filter(ch -> ch == '/').count();
            String name = p.substring(p.lastIndexOf('/') + 1);
            System.out.printf("    %s%-22s czxid=%d v%d%s%s%n", "  ".repeat(depth - 1), name, z.czxid, z.version,
                    z.data.isEmpty() ? "" : "  \"" + z.data + "\"", z.ephemeralOwner != 0 ? String.format("  efêmero (sessão 0x%x)", z.ephemeralOwner) : "");
        });
    }
}
