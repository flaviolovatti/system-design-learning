package systemdesign.messaging.priorityqueue;

/**
 * Uma fonte de mensagens: a cada ms chega uma mensagem com probabilidade perHundredK / 100.000.
 * A carga que o fluxo coloca num worker é perHundredK / 100.000 × serviceMs.
 */
public record Flow(String name, int cls, int tenant, int perHundredK, int serviceMs) {

    /** Fluxo com carga (fração de um worker) e tempo de serviço dados. */
    public static Flow ofLoad(String name, int cls, int tenant, double load, int serviceMs) {
        return new Flow(name, cls, tenant, (int) Math.round(load * 100_000 / serviceMs), serviceMs);
    }

    public double load() {
        return perHundredK / 100_000.0 * serviceMs;
    }
}
