package systemdesign.casestudies.ridematching;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A viagem como máquina de estados, alimentada por eventos que chegam do app do passageiro, do app do
 * motorista e do despachante, pela rede (podem chegar duplicados e fora de ordem).
 *
 *   SOLICITADA → ATRIBUIDA → MOTORISTA_CHEGOU → EM_VIAGEM → CONCLUIDA
 *        ↘ CANCELADA (pelo passageiro, só antes de a viagem começar)
 *
 * Versão ingênua: cada evento sobrescreve o estado. Versão guardada: um único dono por viagem aplica os
 * eventos em sequência, ignora duplicatas pelo id do evento, segura o que chegou antes da hora até a
 * transição ficar válida e recusa a transição impossível (cancelar uma viagem que já começou).
 */
final class Trip {

    enum State { SOLICITADA, ATRIBUIDA, MOTORISTA_CHEGOU, EM_VIAGEM, CONCLUIDA, CANCELADA }

    record Event(long id, State to) {
    }

    static final Map<State, Set<State>> ALLOWED = Map.of(
            State.SOLICITADA, EnumSet.of(State.ATRIBUIDA, State.CANCELADA),
            State.ATRIBUIDA, EnumSet.of(State.MOTORISTA_CHEGOU, State.CANCELADA),
            State.MOTORISTA_CHEGOU, EnumSet.of(State.EM_VIAGEM, State.CANCELADA),
            State.EM_VIAGEM, EnumSet.of(State.CONCLUIDA),
            State.CONCLUIDA, EnumSet.noneOf(State.class),
            State.CANCELADA, EnumSet.noneOf(State.class));

    private Trip() {
    }

    static State naive(List<Event> arrivals) {
        State s = State.SOLICITADA;
        for (Event e : arrivals) s = e.to();
        return s;
    }

    /** Devolve o estado final e conta os eventos recusados em {@code rejected[0]}. */
    static State guarded(List<Event> arrivals, int[] rejected) {
        State s = State.SOLICITADA;
        Set<Long> seen = new HashSet<>();
        List<Event> held = new ArrayList<>();
        for (Event e : arrivals) {
            if (!seen.add(e.id())) continue;                     // duplicata: já aplicada
            held.add(e);
            boolean progress = true;
            while (progress) {                                   // aplica tudo o que ficou válido
                progress = false;
                for (var it = held.iterator(); it.hasNext(); ) {
                    Event h = it.next();
                    if (ALLOWED.get(s).contains(h.to())) { s = h.to(); it.remove(); progress = true; }
                }
            }
        }
        // o que sobrou nunca vai ficar válido (por exemplo, "cancelar" depois de EM_VIAGEM): recusado
        rejected[0] += held.size();
        return s;
    }
}
