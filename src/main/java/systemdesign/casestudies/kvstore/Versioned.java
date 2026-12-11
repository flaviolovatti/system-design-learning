package systemdesign.casestudies.kvstore;

/**
 * Uma versão: o valor, o CONTEXTO (o vector clock do que o cliente tinha lido) e o PONTO desta escrita
 * (coordenador, contador sempre crescente desse coordenador). É o "dotted version vector" do Riak 2.0:
 * uma versão descende de outra só se o contexto lido continha o ponto da outra.
 *
 * Sem o ponto, duas escritas feitas a partir do mesmo contexto pelo mesmo coordenador ganhariam o mesmo
 * relógio e uma seria descartada como repetida (o cenário 4 mostrava isso antes da correção).
 *
 * {@code wallClockMs} só serve para comparar com last-write-wins.
 */
record Versioned(String value, VClock ctx, String actor, long counter, long wallClockMs) {

    /** O relógio completo: o contexto mais o ponto desta escrita. É o que o cliente manda de volta como contexto. */
    VClock full() {
        return ctx.with(actor, counter);
    }

    /** Esta versão foi escrita por quem já tinha visto {@code o}? */
    boolean descends(Versioned o) {
        return ctx.get(o.actor) >= o.counter;
    }

    boolean sameEvent(Versioned o) {
        return actor.equals(o.actor) && counter == o.counter;
    }
}
