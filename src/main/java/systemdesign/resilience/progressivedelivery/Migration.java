package systemdesign.resilience.progressivedelivery;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Trocar a coluna {@code nome} por {@code nome_completo} sem impedir o rollback.
 *
 * Durante um canary, as DUAS versões do código rodam ao mesmo tempo sobre o MESMO banco. E um rollback
 * volta o código, não os dados. Então o schema tem que servir às duas versões, nos dois sentidos.
 *
 *  - RENAME: renomeia a coluna e sobe a v2. A v1, que ainda atende 90%, quebra na hora.
 *  - NEW_ONLY: cria a coluna nova e a v2 só usa ela. A v1 lê a antiga, que ficou para trás.
 *  - EXPAND_CONTRACT: cria a nova (expandir) e copia o histórico (backfill). A v2 grava nas DUAS e, enquanto
 *    a v1 existir, ainda LÊ a antiga, que segue sendo a fonte da verdade. Só quando a v1 sumiu vem a v3, que lê
 *    a nova; e só depois a antiga é removida (contrair). Cada passo pode voltar um passo.
 */
final class Migration {

    enum Plan {
        RENAME("renomear a coluna e subir a v2"),
        NEW_ONLY("coluna nova; a v2 só usa a nova"),
        EXPAND_CONTRACT("expandir → migrar → contrair");

        final String label;

        Plan(String label) {
            this.label = label;
        }
    }

    record Result(long errors, long staleReads, long staleAfterRollback, long reads) {
    }

    private static final class Row {
        String nome, nomeCompleto;
    }

    static Result run(Plan plan, int customers, int opsCanary, int opsAfterRollback, double canaryShare, long seed) {
        Random rnd = new Random(seed);
        Map<Integer, Row> table = new HashMap<>();
        Map<Integer, String> truth = new HashMap<>();
        for (int i = 0; i < customers; i++) {
            Row r = new Row();
            r.nome = "cliente " + i;
            table.put(i, r);
            truth.put(i, r.nome);
        }
        boolean hasOld = true, hasNew = false;
        // migração de schema que acompanha o deploy
        switch (plan) {
            case RENAME -> {
                for (Row r : table.values()) { r.nomeCompleto = r.nome; r.nome = null; }
                hasOld = false;
                hasNew = true;
            }
            case NEW_ONLY -> hasNew = true;
            case EXPAND_CONTRACT -> {
                hasNew = true;
                for (Row r : table.values()) r.nomeCompleto = r.nome;   // backfill
            }
        }
        long errors = 0, stale = 0, staleAfter = 0, reads = 0;
        int version = 0;
        for (int op = 0; op < opsCanary + opsAfterRollback; op++) {
            boolean rolledBack = op >= opsCanary;
            boolean v2 = !rolledBack && rnd.nextDouble() < canaryShare;
            int id = rnd.nextInt(customers);
            Row row = table.get(id);
            boolean write = rnd.nextBoolean();
            if (write) {
                String value = "nome v" + (++version);
                if (!v2) {                                           // v1 só conhece "nome"
                    if (!hasOld) { errors++; continue; }
                    row.nome = value;
                } else if (plan == Plan.EXPAND_CONTRACT) {
                    row.nome = value;
                    row.nomeCompleto = value;
                } else {
                    row.nomeCompleto = value;
                }
                truth.put(id, value);
            } else {
                reads++;
                String seen;
                if (!v2) {
                    if (!hasOld) { errors++; continue; }
                    seen = row.nome;
                } else {
                    seen = plan == Plan.EXPAND_CONTRACT ? row.nome                  // com a v1 no ar, a antiga manda
                            : row.nomeCompleto != null ? row.nomeCompleto : row.nome;
                }
                if (!truth.get(id).equals(seen)) {
                    if (rolledBack) staleAfter++; else stale++;
                }
            }
        }
        return new Result(errors, stale, staleAfter, reads);
    }
}
