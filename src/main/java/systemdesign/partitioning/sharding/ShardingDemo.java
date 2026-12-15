package systemdesign.partitioning.sharding;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.consistenthashing.ConsistentHashRing;
import systemdesign.partitioning.consistenthashing.HashFunction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Demo de sharding e resharding em 7 cenários.
 * Acompanhe a saída junto com docs/partitioning/29-sharding.html.
 */
public class ShardingDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_rangeVsHash();
        scenario2_scatterGather();
        scenario3_hotKey();
        scenario4_resharding();
        scenario5_dynamicSplit();
        scenario6_onlineMigration();
        scenario7_secondaryIndex();
    }

    /** Faixa × hash com chaves que crescem no tempo: hotspot na escrita × scan espalhado. */
    static void scenario1_rangeVsHash() {
        title("Cenário 1 — Por faixa × por hash: pedidos com chave pelo horário (8 shards)");
        int shards = 8, existing = 800_000, fresh = 100_000;
        // pedidos dos últimos 80 dias, 10.000 por dia; a chave começa pelo horário (ordenável)
        List<String> past = new ArrayList<>();
        for (int i = 0; i < existing; i++) past.add(orderKey(i));
        // pontos de corte escolhidos para dividir igualmente os dados QUE JÁ EXISTEM
        String[] cuts = new String[shards - 1];
        for (int s = 1; s < shards; s++) cuts[s - 1] = past.get(s * existing / shards);
        Routers.RangeRouter range = new Routers.RangeRouter(cuts);
        Routers.HashModRouter hash = new Routers.HashModRouter(shards);

        int[] rangeLoad = new int[shards], hashLoad = new int[shards];
        for (int i = existing; i < existing + fresh; i++) {        // os próximos 10 dias de pedidos novos
            String k = orderKey(i);
            rangeLoad[range.shardOf(k)]++;
            hashLoad[hash.shardOf(k)]++;
        }
        String dayFrom = orderKey(790_000), dayTo = orderKey(799_999);
        int hashScanShards = 0;
        boolean[] touched = new boolean[shards];
        for (int i = 790_000; i < 800_000; i++) touched[hash.shardOf(orderKey(i))] = true;
        for (boolean b : touched) if (b) hashScanShards++;

        System.out.println("  100 mil pedidos NOVOS, por shard:");
        System.out.printf("    por faixa: %s  → o shard 7 recebe %s%n", Arrays.toString(rangeLoad), pct(rangeLoad[7], fresh));
        System.out.printf("    por hash:  %s  → maior/média = %.2f%n", Arrays.toString(hashLoad), maxOverMean(hashLoad));
        System.out.println("  \"todos os pedidos de ontem\" (10 mil chaves vizinhas):");
        System.out.printf("    por faixa: lê %d shard · por hash: lê %d shards%n", range.shardsForScan(dayFrom, dayTo), hashScanShards);
        System.out.println("  » Faixa com chave crescente: o shard do fim leva toda escrita nova. Os outros 7 só guardam o passado.");
        System.out.println("  » Hash espalha as escritas, mas qualquer consulta por intervalo vira pergunta para todos os shards.");
    }

    /** Consulta que precisa de vários shards: a latência é a do mais lento. */
    static void scenario2_scatterGather() {
        title("Cenário 2 — Scatter-gather: a consulta espera o shard mais lento (20 mil consultas)");
        Random rnd = new Random(3);
        System.out.printf("  %-32s %8s %8s %8s%n", "shards consultados", "p50", "p90", "p99");
        for (int fanout : new int[]{1, 4, 16, 64}) {
            double[] lat = new double[20_000];
            for (int q = 0; q < lat.length; q++) {
                double worst = 0;
                for (int s = 0; s < fanout; s++) worst = Math.max(worst, shardLatency(rnd));
                lat[q] = worst;
            }
            Arrays.sort(lat);
            System.out.printf("  %-32s %5.1f ms %5.1f ms %5.1f ms%n", fanout == 1 ? "1 (chave de shard na consulta)" : String.valueOf(fanout),
                    lat[lat.length / 2], lat[lat.length * 9 / 10], lat[lat.length * 99 / 100]);
        }
        System.out.println("  cada shard: 4 ms + exponencial de média 1 ms, e 1% das respostas leva 40 a 120 ms (GC, disco, vizinho barulhento)");
        System.out.println("  » Com 1 shard, só 1% das consultas sofre. Com 64, quase metade pega pelo menos um shard lento.");
        System.out.println("  » Por isso a chave de shard deve ser o que as consultas mais frequentes já trazem (cliente, tenant, conta).");
    }

    /** Uma chave muito popular sobrecarrega o seu shard; o sufixo espalha, e cobra na leitura. */
    static void scenario3_hotKey() {
        title("Cenário 3 — Chave quente: uma celebridade com 30% do tráfego (16 shards, 1 milhão de escritas)");
        int shards = 16, n = 1_000_000;
        System.out.printf("  %-30s %18s %22s%n", "", "maior shard ÷ média", "leituras por consulta");
        for (int salt : new int[]{1, 4, 16, 64}) {
            Random rnd = new Random(5);
            int[] load = new int[shards];
            for (int i = 0; i < n; i++) {
                String key = rnd.nextDouble() < 0.3 ? "feed:celebridade#" + rnd.nextInt(salt) : "feed:user-" + rnd.nextInt(200_000) + "#0";
                load[Hash.mod(key, shards)]++;
            }
            System.out.printf("  %-30s %18.2f %22d%n", salt == 1 ? "sem sufixo" : "sufixo aleatório de 0 a " + (salt - 1), maxOverMean(load), salt);
        }
        System.out.println("  » Sem sufixo, um shard faz quase 6 vezes o trabalho médio, e nenhuma quantidade de shards resolve.");
        System.out.println("  » Com o sufixo, a escrita da celebridade vai para até k shards; ler o feed dela passa a juntar k pedaços.");
        System.out.println("  » Só vale para as poucas chaves que precisam: aplicar a todas multiplica o custo de toda leitura.");
    }

    /** Quanto dado se move ao adicionar um nó, em cada esquema. */
    static void scenario4_resharding() {
        title("Cenário 4 — Resharding: 1 milhão de chaves, adicionando nós");
        int n = 1_000_000;
        List<String> keys = new ArrayList<>(n);
        for (int i = 0; i < n; i++) keys.add("user:" + i);
        System.out.printf("  %-38s %14s %14s %14s%n", "", "8 → 9 nós", "8 → 16 nós", "maior ÷ média");
        // hash mod N
        System.out.printf("  %-38s %14s %14s %14.2f%n", "hash mod N", pct(movedMod(keys, 8, 9), n), pct(movedMod(keys, 8, 16), n), balanceMod(keys, 9));
        // consistent hashing (exemplo 04)
        long[] ch = movedRing(keys, 8, 9, 16);
        System.out.printf("  %-38s %14s %14s %14.2f%n", "consistent hashing (100 vnodes/nó)", pct(ch[0], n), pct(ch[1], n), ch[2] / 1000.0);
        // slots fixos
        long[] sl = movedSlots(keys, 16_384, 8, 9, 16);
        System.out.printf("  %-38s %14s %14s %14.2f%n", "16.384 slots fixos (Redis Cluster)", pct(sl[0], n), pct(sl[1], n), sl[2] / 1000.0);
        System.out.printf("  slots que mudaram de dono: 8 → 9 nós = %,d de 16.384; 8 → 16 nós = %,d (somando os 8 passos de um nó cada: %,d movimentos)%n", sl[3], sl[5], sl[4]);
        System.out.println("  cada slot vai inteiro para o nó novo: nenhuma chave é recalculada, só a tabela slot → nó muda");
        System.out.println("  ideal: 8 → 9 move 1/9 = 11,1%; 8 → 16 move 1/2 = 50,0%");
        System.out.println("  » mod N muda o shard de quase toda chave quando N muda. Os outros dois movem só o necessário.");
        System.out.println("  » Slots fixos: a regra chave → slot nunca muda; só a tabela slot → nó, que é pequena e fácil de distribuir.");
    }

    /** Faixas que se dividem quando crescem: o particionamento acompanha onde os dados estão. */
    static void scenario5_dynamicSplit() {
        title("Cenário 5 — Split dinâmico de faixas: 200 mil chaves, máximo de 10 mil por faixa");
        RangeSplitter rs = new RangeSplitter(10_000);
        Random rnd = new Random(9);
        List<Integer> checkpoints = List.of(1_000, 10_001, 50_000, 100_000, 200_000);
        System.out.printf("  %12s %8s %22s%n", "chaves", "faixas", "faixas em \"user:4\"");
        for (int i = 1; i <= 200_000; i++) {
            // 50% das chaves novas vêm de user:4xxxx (um bairro de ids muito ativo); o resto, de user:00000–99999
            int id = rnd.nextDouble() < 0.5 ? 40_000 + rnd.nextInt(10_000) : rnd.nextInt(100_000);
            rs.insert(String.format("user:%05d-%06d", id, i));
            if (checkpoints.contains(i)) System.out.printf("  %,12d %8d %22d%n", i, rs.rangeCount(), rs.rangesStartingWith("user:4"));
        }
        List<Integer> sizes = new ArrayList<>(rs.sizes());
        Collections.sort(sizes);
        System.out.printf("  tamanho das faixas no fim: menor %,d · mediana %,d · maior %,d chaves%n", sizes.get(0), sizes.get(sizes.size() / 2), sizes.get(sizes.size() - 1));
        System.out.println("  » user:4xxxx é 10% do espaço de chaves e recebeu 55% dos dados; ficou com mais da metade das faixas.");
        System.out.println("  » No começo há uma faixa só, num nó só: por isso bancos assim oferecem pre-split para cargas que nascem grandes.");
    }

    /** Mover dados com escritas acontecendo: o que dá errado e o que dá certo. */
    static void scenario6_onlineMigration() {
        title("Cenário 6 — Migração online de um slot: 100 mil chaves de 1 KB, 2.000 escritas/s durante a cópia");
        System.out.printf("  %-44s %10s %14s %14s %14s%n", "", "duração", "escritas", "copiadas", "erradas em B");
        for (OnlineMigration.Mode m : OnlineMigration.Mode.values()) {
            OnlineMigration.Result r = OnlineMigration.run(m, 100_000, 2_000, 20_000, 1_000, 50, 1_024, 13);
            String label = switch (m) {
                case COPY_ONLY -> "só cópia, sem dupla escrita";
                case DUAL_WRITE_BLIND_COPY -> "dupla escrita + cópia que sobrescreve";
                case DUAL_WRITE_VERSIONED_COPY -> "dupla escrita + cópia condicional (versão)";
            };
            System.out.printf("  %-44s %8.2f s %,14d %,14d %,14d%n", label, r.durationMs() / 1000.0, r.writesDuringMigration(), r.keysCopied(), r.staleKeys());
        }
        System.out.println("  cópia: lotes de 1.000 chaves a 20 mil chaves/s; cada lote é lido de A e gravado em B 50 ms depois");
        System.out.println("  » Sem dupla escrita, toda chave alterada depois de copiada fica velha em B: no cutover, essas escritas somem.");
        System.out.println("  » Com dupla escrita, ainda dá errado se o copiador gravar às cegas um valor que leu antes de uma escrita nova.");
        System.out.println("  » A cópia condicional (só grava se B não tem versão mais nova) fecha a janela: 0 chaves erradas.");
    }

    /** Buscar por um campo que não é a chave de shard. */
    static void scenario7_secondaryIndex() {
        title("Cenário 7 — Índice secundário: buscar usuário por e-mail (shard pela chave user_id, 16 shards)");
        int shards = 16, users = 100_000, ops = 10_000;
        Random rnd = new Random(17);
        Map<String, Integer> userShard = new HashMap<>();
        for (int i = 0; i < users; i++) userShard.put("email-" + i, Hash.mod("user:" + i, shards));
        long localReadReq = 0, globalReadReq = 0, localWriteShards = 0, globalWriteShards = 0, globalCrossShard = 0;
        for (int i = 0; i < ops; i++) {
            int u = rnd.nextInt(users);
            String email = "email-" + u;
            localReadReq += shards;                                   // local: cada shard só indexa os seus; pergunta a todos
            globalReadReq += 1 + 1;                                   // global: shard do índice (por e-mail) e depois o shard do usuário
            localWriteShards += 1;                                    // local: o índice mora junto do dado
            int dataShard = userShard.get(email), indexShard = Hash.mod(email, shards);
            globalWriteShards += dataShard == indexShard ? 1 : 2;
            if (dataShard != indexShard) globalCrossShard++;
        }
        System.out.printf("  %-28s %24s %26s%n", "", "requisições por busca", "shards tocados por escrita");
        System.out.printf("  %-28s %24.1f %26.2f%n", "índice local (por shard)", (double) localReadReq / ops, (double) localWriteShards / ops);
        System.out.printf("  %-28s %24.1f %26.2f%n", "índice global (por e-mail)", (double) globalReadReq / ops, (double) globalWriteShards / ops);
        System.out.printf("  no índice global, %s das escritas tocam 2 shards (dado e índice em lugares diferentes)%n", pct(globalCrossShard, ops));
        System.out.println("  » Local: escrever é barato, buscar é scatter-gather. Global: buscar é barato, escrever vira transação entre shards");
        System.out.println("    (ou o índice é atualizado depois e fica um pouco atrasado, como os GSIs do DynamoDB).");
    }

    // ---------- helpers ----------

    static String orderKey(int i) {
        // 10.000 pedidos por dia, a partir de 2026-09-01; a chave começa pelo horário
        long secondsOfPeriod = i * 8L;                                  // 86.400 s / 10.000 ≈ 8,64 s; 8 s para simplificar
        return String.format("pedido:%010d-%06d", 1_788_000_000L + secondsOfPeriod, i);
    }

    static double shardLatency(Random rnd) {
        double base = 4 - Math.log(1 - rnd.nextDouble());
        return rnd.nextDouble() < 0.01 ? base + 40 + rnd.nextDouble() * 80 : base;
    }

    static long movedMod(List<String> keys, int from, int to) {
        long moved = 0;
        for (String k : keys) if (Hash.mod(k, from) != Hash.mod(k, to)) moved++;
        return moved;
    }

    static double balanceMod(List<String> keys, int n) {
        int[] load = new int[n];
        for (String k : keys) load[Hash.mod(k, n)]++;
        return maxOverMean(load);
    }

    /** {movidas 8→9, movidas 8→16, balanceamento com 9 nós × 1000}. */
    static long[] movedRing(List<String> keys, int from, int to1, int to2) {
        ConsistentHashRing ring = new ConsistentHashRing(HashFunction.md5(), 100);
        for (int i = 0; i < from; i++) ring.addNode("n" + i);
        String[] before = new String[keys.size()];
        for (int i = 0; i < keys.size(); i++) before[i] = ring.nodeFor(keys.get(i));
        long moved9 = 0, moved16 = 0;
        Map<String, Integer> load9 = new HashMap<>();
        for (int i = from; i < to2; i++) {
            ring.addNode("n" + i);
            if (i == to1 - 1) {
                for (int j = 0; j < keys.size(); j++) {
                    String now = ring.nodeFor(keys.get(j));
                    if (!now.equals(before[j])) moved9++;
                    load9.merge(now, 1, Integer::sum);
                }
            }
        }
        for (int j = 0; j < keys.size(); j++) if (!ring.nodeFor(keys.get(j)).equals(before[j])) moved16++;
        int[] l = load9.values().stream().mapToInt(Integer::intValue).toArray();
        return new long[]{moved9, moved16, Math.round(maxOverMean(l) * 1000)};
    }

    /** {movidas 8→9, movidas 8→16, balanceamento com 9 nós × 1000, slots movidos 8→9, movimentos de slot somados 8→16, slots com dono diferente no fim}. */
    static long[] movedSlots(List<String> keys, int slots, int from, int to1, int to2) {
        Routers.SlotMap map = new Routers.SlotMap(slots, from);
        int[] before = new int[keys.size()];
        for (int i = 0; i < keys.size(); i++) before[i] = map.shardOf(keys.get(i));
        long slotsMoved9 = 0, slotsMoved16 = 0, moved9 = 0;
        int[] load9 = null;
        for (int n = from + 1; n <= to2; n++) {
            int movedNow = map.addNode().size();
            slotsMoved16 += movedNow;
            if (n == to1) {
                slotsMoved9 = movedNow;
                load9 = new int[n];
                for (int i = 0; i < keys.size(); i++) {
                    int s = map.shardOf(keys.get(i));
                    load9[s]++;
                    if (s != before[i]) moved9++;
                }
            }
        }
        long moved16 = 0;
        for (int i = 0; i < keys.size(); i++) if (map.shardOf(keys.get(i)) != before[i]) moved16++;
        long netSlots = 0;
        for (int s = 0; s < slots; s++) if (map.owner[s] != (int) ((long) s * from / slots)) netSlots++;
        return new long[]{moved9, moved16, Math.round(maxOverMean(load9) * 1000), slotsMoved9, slotsMoved16, netSlots};
    }

    static double maxOverMean(int[] load) {
        long sum = 0;
        int max = 0;
        for (int l : load) {
            sum += l;
            max = Math.max(max, l);
        }
        return max / ((double) sum / load.length);
    }

    static String pct(long part, long total) {
        return String.format("%.1f%%", 100.0 * part / total);
    }
}
