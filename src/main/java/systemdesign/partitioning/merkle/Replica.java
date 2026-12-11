package systemdesign.partitioning.merkle;

import java.util.Map;
import java.util.TreeMap;

/**
 * Uma réplica: chave → valor versionado por timestamp (last-write-wins, como no Cassandra).
 *
 * Réplicas divergem o tempo todo num sistema com quórum (exemplo 10): uma escrita com W = 2 de N = 3
 * pode nunca chegar à terceira réplica, e o hinted handoff que deveria entregá-la depois pode se
 * perder (o nó que guardava o hint caiu, ou o hint expirou). Anti-entropy é o processo de fundo que
 * encontra e corrige essas diferenças.
 */
final class Replica {

    record Versioned(String value, long ts) {
        int sizeBytes(String key) {
            return key.length() + value.length() + 8;
        }
    }

    final String name;
    final TreeMap<String, Versioned> data = new TreeMap<>();
    /** Para a demo: atraso do relógio desta réplica, em ms (timestamps saem menores do que deveriam). */
    long clockSkewMs;

    Replica(String name) {
        this.name = name;
    }

    /** Escrita de um cliente, carimbada com o relógio local (que pode estar atrasado). */
    void write(String key, String value, long realTimeMs) {
        apply(key, new Versioned(value, realTimeMs - clockSkewMs));
    }

    /** Aplica uma versão vinda de fora (reparo). Last-write-wins: fica a de maior timestamp. */
    boolean apply(String key, Versioned v) {
        Versioned cur = data.get(key);
        if (cur != null && cur.ts() >= v.ts()) return false;
        data.put(key, v);
        return true;
    }

    long sizeBytes() {
        long s = 0;
        for (Map.Entry<String, Versioned> e : data.entrySet()) s += e.getValue().sizeBytes(e.getKey());
        return s;
    }
}
