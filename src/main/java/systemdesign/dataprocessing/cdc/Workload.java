package systemdesign.dataprocessing.cdc;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * Carga de escrita de uma loja: transações de uma linha sobre uma tabela de produtos.
 *
 *  - 85% mudam o preço, 10% inserem um produto novo, 5% removem um produto;
 *  - 20% das escritas vão para 10 produtos populares (o que faz duas escritas na mesma linha
 *    ficarem próximas no tempo);
 *  - 95% das transações duram 1 a 20 ms; 5% são longas (0,5 a 3 s): um lote, um job, uma
 *    transação esperando outra coisa.
 */
final class Workload {

    record Tx(long start, long commit, List<Database.Write> writes) {
    }

    final List<Tx> txs = new ArrayList<>();
    final int initialProducts;

    Workload(int initialProducts, int transactions, long durationMs, long seed) {
        this.initialProducts = initialProducts;
        Random rnd = new Random(seed);
        int nextId = initialProducts + 1;
        for (int i = 0; i < transactions; i++) {
            long start = (long) (rnd.nextDouble() * durationMs);
            long dur = rnd.nextDouble() < 0.05 ? 500 + rnd.nextInt(2_500) : 1 + rnd.nextInt(20);
            double r = rnd.nextDouble();
            int id = rnd.nextDouble() < 0.20 ? 1 + rnd.nextInt(10) : 1 + rnd.nextInt(nextId - 1);
            Database.Write w;
            if (r < 0.10) w = new Database.Write(Database.Op.INSERT, nextId++, 10 + rnd.nextInt(990));
            else if (r < 0.15) w = new Database.Write(Database.Op.DELETE, id, 0);
            else w = new Database.Write(Database.Op.UPDATE, id, 10 + rnd.nextInt(990));
            txs.add(new Tx(start, start + dur, List.of(w)));
        }
        txs.sort(Comparator.comparingLong(Tx::commit));
    }

    /** Banco com os produtos iniciais já carregados (antes do período medido). */
    Database freshDatabase() {
        Database db = new Database();
        List<Database.Write> init = new ArrayList<>();
        for (int i = 1; i <= initialProducts; i++) init.add(new Database.Write(Database.Op.INSERT, i, 100));
        db.commit(init, -1_000, -1_000);
        return db;
    }
}
