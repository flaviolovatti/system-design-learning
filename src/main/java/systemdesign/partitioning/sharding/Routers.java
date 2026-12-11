package systemdesign.partitioning.sharding;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Formas de decidir em qual shard mora uma chave.
 *
 *  - Por FAIXA (range): o espaço de chaves é cortado em intervalos contíguos [a, b). Chaves vizinhas ficam
 *    juntas, então um scan de intervalo toca um shard só. O risco é o hotspot: se as chaves novas são
 *    sequenciais (tempo, id auto-incremento), toda escrita cai no último intervalo.
 *  - Por HASH: shard = hash(chave) mod N. Espalha bem qualquer padrão de chave, mas chaves vizinhas vão para
 *    shards diferentes: um scan de intervalo precisa perguntar a todos.
 *  - Por SLOTS fixos: hash(chave) mod S, com S fixo e bem maior que o número de nós (Redis Cluster: 16.384),
 *    e uma tabela slot → nó. Mudar o número de nós é mover slots inteiros, sem recalcular nada.
 */
final class Routers {

    private Routers() {
    }

    interface Router {
        int shardOf(String key);
    }

    /** Faixas definidas por pontos de corte ordenados: shard i guarda [cuts[i-1], cuts[i]). */
    record RangeRouter(String[] cuts) implements Router {
        public int shardOf(String key) {
            int i = Arrays.binarySearch(cuts, key);
            return i >= 0 ? i + 1 : -i - 1;
        }

        int shards() {
            return cuts.length + 1;
        }

        /** Shards que um scan de [from, to] precisa ler. */
        int shardsForScan(String from, String to) {
            return shardOf(to) - shardOf(from) + 1;
        }
    }

    record HashModRouter(int n) implements Router {
        public int shardOf(String key) {
            return Hash.mod(key, n);
        }
    }

    /** Slots fixos com uma tabela slot → nó, rebalanceada movendo slots inteiros. */
    static final class SlotMap implements Router {
        final int slots;
        final int[] owner;
        int nodes;

        SlotMap(int slots, int nodes) {
            this.slots = slots;
            this.nodes = nodes;
            this.owner = new int[slots];
            for (int s = 0; s < slots; s++) owner[s] = (int) ((long) s * nodes / slots);   // faixas contíguas, como o Redis
        }

        int slotOf(String key) {
            return Hash.mod(key, slots);
        }

        public int shardOf(String key) {
            return owner[slotOf(key)];
        }

        /**
         * Adiciona um nó e tira de cada nó antigo só o excesso sobre a nova média.
         * Devolve os slots movidos.
         */
        List<Integer> addNode() {
            int newNode = nodes++;
            int target = slots / nodes;
            int[] count = new int[nodes];
            for (int o : owner) count[o]++;
            List<Integer> moved = new ArrayList<>();
            for (int s = slots - 1; s >= 0 && count[newNode] < target; s--) {
                int o = owner[s];
                if (o != newNode && count[o] > target) {
                    owner[s] = newNode;
                    count[o]--;
                    count[newNode]++;
                    moved.add(s);
                }
            }
            return moved;
        }
    }
}
