package systemdesign.messaging.schemaregistry;

/**
 * Deploy gradual de uma mudança de esquema: 4 produtores e 4 consumidores (um por partição).
 * Etapa 0: todos na versão velha. Etapas 1–8: uma instância por etapa troca para a nova, na ordem escolhida.
 * Em cada etapa, cada produtor escreve 10 mensagens em cada partição (160 por etapa, 1.440 no total).
 * Conta as mensagens que o consumidor da partição não consegue ler.
 */
public final class Rollout {

    public static final int INSTANCES = 4, PER_PAIR = 10, STEPS = 8;

    public record Result(int total, int failures, int[] perStep) { }

    private Rollout() { }

    public static Result run(Schema oldS, Schema newS, boolean consumersFirst) {
        int total = 0, failures = 0;
        int[] perStep = new int[STEPS + 1];
        boolean newOld = Compatibility.canRead(newS, oldS).isEmpty();   // consumidor novo lê dado velho?
        boolean oldNew = Compatibility.canRead(oldS, newS).isEmpty();   // consumidor velho lê dado novo?
        for (int step = 0; step <= STEPS; step++) {
            int upgradedConsumers = consumersFirst ? Math.min(step, INSTANCES) : Math.max(0, step - INSTANCES);
            int upgradedProducers = consumersFirst ? Math.max(0, step - INSTANCES) : Math.min(step, INSTANCES);
            for (int p = 0; p < INSTANCES; p++) {
                boolean pNew = p < upgradedProducers;
                for (int c = 0; c < INSTANCES; c++) {
                    boolean cNew = c < upgradedConsumers;
                    boolean ok = pNew == cNew || (cNew ? newOld : oldNew);
                    total += PER_PAIR;
                    if (!ok) { failures += PER_PAIR; perStep[step] += PER_PAIR; }
                }
            }
        }
        return new Result(total, failures, perStep);
    }
}
