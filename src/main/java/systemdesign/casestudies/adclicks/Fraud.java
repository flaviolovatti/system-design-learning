package systemdesign.casestudies.adclicks;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Regras simples de fraude: uma chave que passa de {@code limit} cliques num minuto tem todos os
 * cliques daquela chave/minuto marcados como suspeitos (não cobrados, vão para revisão).
 */
final class Fraud {

    record Result(String rule, long botFlagged, long botTotal, long legitFlagged, long legitTotal) {
    }

    private Fraud() {
    }

    static Result run(String rule, List<Click> events, Function<Click, String> keyOf, int limit) {
        Map<String, Integer> perMinute = new HashMap<>();
        for (Click c : events) perMinute.merge(keyOf.apply(c) + "@" + c.minute(), 1, Integer::sum);
        long botF = 0, botT = 0, legF = 0, legT = 0;
        for (Click c : events) {
            boolean flagged = perMinute.get(keyOf.apply(c) + "@" + c.minute()) > limit;
            if (c.bot()) {
                botT++;
                if (flagged) botF++;
            } else {
                legT++;
                if (flagged) legF++;
            }
        }
        return new Result(rule, botF, botT, legF, legT);
    }
}
