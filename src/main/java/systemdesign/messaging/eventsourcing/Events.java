package systemdesign.messaging.eventsourcing;

/**
 * Os eventos da conta: fatos no passado, imutáveis. Nunca são editados nem apagados.
 *
 * Nomes no passado ("Depositado", não "Depositar"): um evento é algo que JÁ aconteceu e foi
 * aceito. Comandos (intenções) podem ser recusados; eventos, não.
 */
final class Events {

    sealed interface Event permits ContaAberta, Depositado, Sacado, DepositadoV1 {}

    record ContaAberta(String titular) implements Event {}

    /** Valores em centavos (long): dinheiro nunca em double. */
    record Depositado(long centavos, String descricao) implements Event {}

    record Sacado(long centavos, String descricao) implements Event {}

    /**
     * Versão ANTIGA do evento de depósito, de antes de uma mudança de schema: valor em reais,
     * como double, sem descrição. Eventos antigos continuam no store para sempre, então o código
     * precisa saber lê-los. Ver {@link Upcaster}.
     */
    record DepositadoV1(double reais) implements Event {}

    /** Converte eventos antigos para o formato atual NA LEITURA. O que está gravado não muda. */
    static final class Upcaster {
        static Event upcast(Event e) {
            if (e instanceof DepositadoV1 v1) return new Depositado(Math.round(v1.reais() * 100), "(migrado da v1)");
            return e;
        }
    }

    private Events() {}
}
