package systemdesign.casestudies.ticketing;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * A abertura das vendas: 50 mil lugares em 10 setores, 200 mil compradores no primeiro minuto.
 *
 * Cada comprador VÊ o mapa (que pode vir de um cache com TTL), pensa e CLICA. O clique é um UPDATE condicional
 * (o assento só fica dele se ainda estiver livre), então nunca há venda dupla: o que muda entre as estratégias é
 * quantos cliques batem num assento que já foi e quantos compradores desistem frustrados.
 *
 *  - MELHOR_DO_MAPA: o app escolhe sozinho o melhor assento livre que aparece no mapa (escolha automática feita no
 *                    cliente). Todos os que viram o mesmo mapa escolhem o MESMO assento.
 *  - ALEATORIO_TOP:  a pessoa escolhe um entre os 100 melhores livres do setor que aparecem no mapa.
 *  - SERVIDOR:       o cliente pede "1 lugar no setor X" e o servidor entrega o melhor livre de verdade, numa
 *                    operação atômica. Não há mapa no caminho da compra.
 *
 * Cada comprador tenta até 5 vezes; depois de 5 cliques em assentos já tomados, desiste.
 */
final class OpeningSale {

    enum Strategy { MELHOR_DO_MAPA, ALEATORIO_TOP, SERVIDOR }

    record Result(Strategy strategy, double ttlMs, int sold, double soldOutAtS, long clicks, long conflicts,
                  int gaveUp, long mapReads) {
    }

    static final int SECTIONS = 10, PER_SECTION = 5_000, SEATS = SECTIONS * PER_SECTION, MAX_TRIES = 5;

    private OpeningSale() {
    }

    static Result run(Strategy strategy, double ttlMs, int buyers, long seed) {
        Random rnd = new Random(seed);
        EventLoop loop = new EventLoop();
        List<TreeSet<Integer>> free = new ArrayList<>();
        for (int s = 0; s < SECTIONS; s++) {
            TreeSet<Integer> set = new TreeSet<>();
            for (int i = 0; i < PER_SECTION; i++) set.add(i);      // 0 = melhor lugar do setor (mais perto do palco)
            free.add(set);
        }
        int[][] snapshot = new int[SECTIONS][];
        double[] snapshotAt = {-1};
        long[] mapReads = {0}, clicks = {0}, conflicts = {0};
        int[] sold = {0}, gaveUp = {0};
        double[] soldOutAt = {Double.NaN};

        for (int b = 0; b < buyers; b++) {
            double arrive = 60_000 * Math.pow(rnd.nextDouble(), 3);  // concentrado no começo: metade chega nos primeiros 7,5 s
            int section = rnd.nextInt(SECTIONS);
            double think = strategy == Strategy.MELHOR_DO_MAPA ? 200 : 1_000 + rnd.nextDouble() * 3_000;
            Set<Integer> failed = new HashSet<>();
            int[] tries = {0};
            Runnable[] view = new Runnable[1];
            view[0] = () -> {
                if (sold[0] >= SEATS) return;
                Integer choice;
                if (strategy == Strategy.SERVIDOR) {
                    choice = null;                                     // o servidor escolhe no clique
                } else {
                    int[] seen = seenFreeList(free, section, ttlMs, loop.now, snapshot, snapshotAt, mapReads);
                    choice = pick(strategy, seen, failed, rnd);
                    if (choice == null) return;                        // o mapa mostra o setor esgotado
                }
                Integer target = choice;
                loop.after(think, () -> {
                    clicks[0]++;
                    tries[0]++;
                    boolean ok;
                    int seatTaken = -1;
                    if (strategy == Strategy.SERVIDOR) {
                        ok = false;
                        for (int k = 0; k < SECTIONS && !ok; k++) {      // setor pedido; se esgotou, o próximo com lugar
                            TreeSet<Integer> set = free.get((section + k) % SECTIONS);
                            if (!set.isEmpty()) { set.pollFirst(); ok = true; }
                        }
                    } else {
                        ok = free.get(section).remove(target);          // UPDATE ... WHERE status = 'FREE'
                        seatTaken = target;
                    }
                    if (ok) {
                        sold[0]++;
                        if (sold[0] == SEATS) soldOutAt[0] = loop.now / 1000;
                        return;
                    }
                    if (sold[0] >= SEATS) return;
                    conflicts[0]++;
                    if (seatTaken >= 0) failed.add(seatTaken);
                    if (tries[0] >= MAX_TRIES) { gaveUp[0]++; return; }
                    view[0].run();                                      // olha o mapa de novo e tenta outro
                });
            };
            loop.at(arrive, view[0]);
        }
        loop.run();
        return new Result(strategy, ttlMs, sold[0], soldOutAt[0], clicks[0], conflicts[0], gaveUp[0], mapReads[0]);
    }

    /** O que o comprador vê: o estado de agora (TTL 0, uma leitura no banco por visualização) ou o retrato do cache. */
    private static int[] seenFreeList(List<TreeSet<Integer>> free, int section, double ttlMs, double now,
                                      int[][] snapshot, double[] snapshotAt, long[] mapReads) {
        if (ttlMs <= 0) {
            mapReads[0]++;
            int[] top = new int[Math.min(100, free.get(section).size())];
            Iterator<Integer> it = free.get(section).iterator();
            for (int i = 0; i < top.length; i++) top[i] = it.next();
            return top;
        }
        if (snapshotAt[0] < 0 || now - snapshotAt[0] >= ttlMs) {     // cache vencido: um comprador paga a leitura do mapa inteiro
            mapReads[0]++;
            for (int s = 0; s < SECTIONS; s++) snapshot[s] = free.get(s).stream().mapToInt(Integer::intValue).toArray();
            snapshotAt[0] = now - (now % ttlMs);
        }
        return snapshot[section];
    }

    private static Integer pick(Strategy strategy, int[] seen, Set<Integer> failed, Random rnd) {
        List<Integer> candidates = new ArrayList<>();
        for (int seat : seen) {
            if (failed.contains(seat)) continue;
            candidates.add(seat);
            if (candidates.size() == (strategy == Strategy.MELHOR_DO_MAPA ? 1 : 100)) break;
        }
        if (candidates.isEmpty()) return null;
        return strategy == Strategy.MELHOR_DO_MAPA ? candidates.get(0) : candidates.get(rnd.nextInt(candidates.size()));
    }
}
