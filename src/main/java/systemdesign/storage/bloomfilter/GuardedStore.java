package systemdesign.storage.bloomfilter;

import java.util.HashMap;
import java.util.Map;

/**
 * Um armazenamento "lento" (disco, banco, outro serviço) com um Bloom filter na frente.
 *
 * O filtro fica na memória e responde antes de ir ao disco:
 *  - "não está"   → devolve vazio sem ler o disco (o caso que economiza);
 *  - "talvez"     → lê o disco; se a chave não estiver lá, foi um falso positivo (leitura desperdiçada).
 *
 * É o padrão de LSM trees (Cassandra, RocksDB, HBase): cada SSTable no disco tem um Bloom filter,
 * e uma leitura só abre os arquivos cujo filtro diz "talvez". O próximo exemplo (18) usa isso.
 *
 * A latência do disco não é simulada com sleep: a demo só conta as leituras.
 */
public class GuardedStore {

    private final Map<String, String> disk = new HashMap<>();
    private final BloomFilter filter;
    private final boolean useFilter;
    private long diskReads;
    private long wastedReads;

    public GuardedStore(BloomFilter filter, boolean useFilter) {
        this.filter = filter;
        this.useFilter = useFilter;
    }

    public void put(String key, String value) {
        disk.put(key, value);
        filter.add(key);                 // o filtro precisa saber de TODA escrita, senão vira falso negativo
    }

    public String get(String key) {
        if (useFilter && !filter.mightContain(key)) {
            return null;                 // certeza: não está. Disco poupado.
        }
        diskReads++;
        String v = disk.get(key);
        if (v == null) wastedReads++;    // fomos ao disco à toa (falso positivo, ou sem filtro)
        return v;
    }

    public long diskReads() {
        return diskReads;
    }

    public long wastedReads() {
        return wastedReads;
    }
}
