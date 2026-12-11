package systemdesign.partitioning.sharding;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Mover um pedaço dos dados (um slot, uma faixa) do shard A para o shard B SEM parar as escritas.
 *
 * Roteiro clássico (Vitess, Redis Cluster, Citus, migrações feitas à mão):
 *   1. DUPLA ESCRITA: toda escrita nova vai para A e para B.
 *   2. CÓPIA em segundo plano: um copiador lê lotes de A e grava em B.
 *   3. VERIFICAÇÃO: B tem tudo que A tem.
 *   4. CUTOVER: leituras passam a ir para B; A deixa de receber escritas daquele slot.
 *
 * O detalhe que derruba migrações: o copiador lê um lote e grava um pouco depois. Se nesse meio-tempo
 * uma escrita nova chegou a B pela dupla escrita, gravar o lote "às cegas" sobrescreve o valor novo com o
 * velho. A cópia precisa ser condicional: só grava se B não tiver uma versão mais nova.
 *
 * Simulação em passos de 1 ms, determinística para uma semente.
 */
final class OnlineMigration {

    enum Mode {
        /** Copia e faz o cutover, sem dupla escrita: o que mudou depois da cópia de cada chave se perde. */
        COPY_ONLY,
        /** Dupla escrita + cópia que sobrescreve sem olhar versão. */
        DUAL_WRITE_BLIND_COPY,
        /** Dupla escrita + cópia condicional pela versão. */
        DUAL_WRITE_VERSIONED_COPY
    }

    record Versioned(long version, String value) {
    }

    record Result(Mode mode, long durationMs, int keysCopied, int writesDuringMigration, int staleKeys, long bytesCopied) {
    }

    static Result run(Mode mode, int keys, int writesPerSecond, int copyKeysPerSecond, int batch, long copyLatencyMs, int valueBytes, long seed) {
        Random rnd = new Random(seed);
        Map<String, Versioned> a = new HashMap<>(), b = new HashMap<>();
        List<String> keyList = new ArrayList<>(keys);
        for (int i = 0; i < keys; i++) {
            String k = "slot-7:chave-" + i;
            keyList.add(k);
            a.put(k, new Versioned(1, "v1"));
        }
        long version = 1;
        int writes = 0, copied = 0, cursor = 0;
        long msPerBatch = Math.max(1, 1000L * batch / copyKeysPerSecond);
        record Pending(long applyAt, List<Map.Entry<String, Versioned>> rows) {
        }
        ArrayDeque<Pending> inFlight = new ArrayDeque<>();
        double writeDebt = 0;
        long t = 0;
        for (; cursor < keys || !inFlight.isEmpty(); t++) {
            // escritas dos clientes
            writeDebt += writesPerSecond / 1000.0;
            while (writeDebt >= 1) {
                writeDebt -= 1;
                String k = keyList.get(rnd.nextInt(keys));
                Versioned v = new Versioned(++version, "v" + version);
                a.put(k, v);
                if (mode != Mode.COPY_ONLY) b.put(k, v);       // dupla escrita
                writes++;
            }
            // copiador: lê um lote de A agora, grava em B daqui a copyLatencyMs
            if (cursor < keys && t % msPerBatch == 0) {
                List<Map.Entry<String, Versioned>> rows = new ArrayList<>(batch);
                for (int i = 0; i < batch && cursor < keys; i++, cursor++) {
                    String k = keyList.get(cursor);
                    rows.add(Map.entry(k, a.get(k)));
                }
                inFlight.add(new Pending(t + copyLatencyMs, rows));
            }
            while (!inFlight.isEmpty() && inFlight.peek().applyAt() <= t) {
                for (Map.Entry<String, Versioned> row : inFlight.poll().rows()) {
                    Versioned cur = b.get(row.getKey());
                    if (mode == Mode.DUAL_WRITE_VERSIONED_COPY && cur != null && cur.version() >= row.getValue().version()) continue;
                    b.put(row.getKey(), row.getValue());
                    copied++;
                }
            }
        }
        // cutover: leituras vão para B. Quantas chaves B tem diferente de A (a verdade)?
        int stale = 0;
        for (String k : keyList) {
            Versioned va = a.get(k), vb = b.get(k);
            if (vb == null || vb.version() != va.version()) stale++;
        }
        return new Result(mode, t, copied, writes, stale, (long) copied * valueBytes);
    }
}
