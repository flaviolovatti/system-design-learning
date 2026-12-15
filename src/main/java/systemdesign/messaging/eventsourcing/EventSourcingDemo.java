package systemdesign.messaging.eventsourcing;

import static systemdesign.common.Console.title;

import systemdesign.messaging.eventsourcing.Account.DomainException;
import systemdesign.messaging.eventsourcing.Events.DepositadoV1;
import systemdesign.messaging.eventsourcing.Events.Depositado;
import systemdesign.messaging.eventsourcing.Events.ContaAberta;
import systemdesign.messaging.eventsourcing.Events.Event;
import systemdesign.messaging.eventsourcing.Projections.Balances;
import systemdesign.messaging.eventsourcing.Projections.DailyDeposits;
import systemdesign.messaging.eventsourcing.Projections.Projector;
import systemdesign.messaging.eventsourcing.Projections.Statement;

import java.util.List;
import java.util.Locale;
import java.util.Random;

import static systemdesign.messaging.eventsourcing.Account.money;

/**
 * Demo de CQRS e event sourcing em 7 cenários.
 * Acompanhe a saída junto com docs/messaging/16-cqrs-event-sourcing.html.
 */
public class EventSourcingDemo {

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_basics();
        scenario2_timeTravel();
        scenario3_concurrency();
        scenario4_snapshots();
        scenario5_projectionLag();
        scenario6_rebuild();
        scenario7_upcasting();
    }

    /** Comandos viram eventos; o estado é a soma dos eventos. */
    static void scenario1_basics() {
        title("Cenário 1 — Comandos, eventos e estado");
        long[] now = {0};
        EventStore store = new EventStore(() -> now[0]);
        Repository repo = new Repository(store, 0);
        repo.execute("conta-1", a -> a.openAccount("Ana"));
        repo.execute("conta-1", a -> a.deposit(50_000, "salário"));
        repo.execute("conta-1", a -> a.withdraw(12_000, "aluguel"));
        repo.execute("conta-1", a -> a.deposit(3_000, "pix da Bia"));
        try {
            repo.execute("conta-1", a -> a.withdraw(100_000, "carro"));
        } catch (DomainException e) {
            System.out.println("  comando \"sacar R$ 1.000,00\" RECUSADO: " + e.getMessage() + " → nenhum evento gravado");
        }
        System.out.println("  stream conta-1 (é TUDO o que é gravado):");
        store.read("conta-1", 0).forEach(s -> System.out.printf("    v%d  %s%n", s.version(), s.event()));
        Account a = repo.load("conta-1");
        System.out.printf("  estado reconstruído: titular %s, saldo R$ %s, versão %d%n", a.holder(), money(a.balance()), a.version());
        System.out.println("  » O saldo não está gravado em lugar nenhum. Ele é a soma dos eventos, recalculada ao carregar.");
    }

    /** Consultar o passado e auditar: de graça com eventos, impossível com UPDATE. */
    static void scenario2_timeTravel() {
        title("Cenário 2 — Viagem no tempo e auditoria");
        long[] now = {0};
        EventStore store = new EventStore(() -> now[0]);
        Repository repo = new Repository(store, 0);
        String[] when = {"01/03", "05/03", "10/03", "15/03", "20/03", "28/03"};
        repo.execute("conta-2", a -> a.openAccount("Caio"));
        now[0] = 1; repo.execute("conta-2", a -> a.deposit(200_000, "salário"));
        now[0] = 2; repo.execute("conta-2", a -> a.withdraw(150_000, "aluguel"));
        now[0] = 3; repo.execute("conta-2", a -> a.withdraw(40_000, "cartão"));
        now[0] = 4; repo.execute("conta-2", a -> a.deposit(10_000, "estorno da loja"));
        now[0] = 5; repo.execute("conta-2", a -> a.withdraw(15_000, "mercado"));
        System.out.println("  \"Qual era o saldo no dia…?\" (reaplica só os eventos até a data)");
        List<EventStore.Stored> all = store.read("conta-2", 0);
        for (int day = 0; day <= 5; day++) {
            int d = day;
            Account past = Account.rehydrate(all.stream().filter(s -> s.at() <= d).toList());
            System.out.printf("    %s → R$ %10s%n", when[day], money(past.balance()));
        }
        System.out.println("  Com CRUD, a tabela teria só: contas(id='conta-2', saldo=50,00). Os outros cinco valores");
        System.out.println("  e o porquê de cada mudança foram sobrescritos por UPDATEs.");
        System.out.println("  » Com eventos, o histórico É o dado: auditoria, \"por que esse saldo?\" e depurar um bug de março");
        System.out.println("    reproduzindo o estado exato daquele dia.");
    }

    /** Dois saques simultâneos: CRUD sem cuidado × append com versão esperada. */
    static void scenario3_concurrency() throws InterruptedException {
        title("Cenário 3 — Dois saques de R$ 80 ao mesmo tempo numa conta com R$ 100");
        long naive = 10_000;
        long readByA = naive, readByB = naive;
        System.out.println("  CRUD (ler, conferir, gravar):");
        System.out.printf("    A lê saldo = R$ %s · B lê saldo = R$ %s%n", money(readByA), money(readByB));
        naive = readByA - 8_000;
        System.out.printf("    A confere (100 ≥ 80), grava saldo = R$ %s%n", money(naive));
        naive = readByB - 8_000;
        System.out.printf("    B confere (100 ≥ 80), grava saldo = R$ %s   ← R$ 160 saíram de uma conta com R$ 100%n", money(naive));

        System.out.println("  Event store (append com versão esperada):");
        long[] now = {0};
        EventStore store = new EventStore(() -> now[0]);
        Repository repo = new Repository(store, 0);
        repo.execute("conta-3", a -> a.openAccount("Duda"));
        repo.execute("conta-3", a -> a.deposit(10_000, "depósito"));
        Account a = repo.load("conta-3"), b = repo.load("conta-3");
        System.out.printf("    A e B carregam a conta: versão %d, saldo R$ %s%n", a.version(), money(a.balance()));
        store.append("conta-3", a.version(), a.withdraw(8_000, "saque A"));
        System.out.printf("    A grava \"Sacado 80\" esperando a versão %d → OK (agora versão %d)%n", a.version(), store.version("conta-3"));
        try {
            store.append("conta-3", b.version(), b.withdraw(8_000, "saque B"));
        } catch (EventStore.ConcurrencyException e) {
            System.out.printf("    B grava esperando a versão %d → CONFLITO (%s)%n", b.version(), e.getMessage());
            Account b2 = repo.load("conta-3");
            try {
                b2.withdraw(8_000, "saque B");
            } catch (DomainException d) {
                System.out.printf("    B recarrega (saldo R$ %s) e decide de novo → RECUSADO: %s%n", money(b2.balance()), d.getMessage());
            }
        }

        // 8 clientes concorrentes, intercalados de forma determinística: a cada rodada, todos carregam a
        // mesma versão e tentam gravar; só o primeiro passa, os outros recebem conflito, recarregam e tentam
        // de novo na rodada seguinte. É o pior caso de disputa, sem depender do escalonador de threads.
        long[] now2 = {0};
        EventStore s2 = new EventStore(() -> now2[0]);
        Repository r2 = new Repository(s2, 0);
        r2.execute("conta-4", x -> x.openAccount("Eva"));
        r2.execute("conta-4", x -> x.deposit(50_000, "depósito"));
        int clients = 8, pending = 100, ok = 0, refused = 0, conflicts = 0, rounds = 0;
        while (pending > 0) {
            rounds++;
            int active = Math.min(clients, pending);
            Account[] loaded = new Account[active];
            for (int c = 0; c < active; c++) loaded[c] = r2.load("conta-4");
            for (int c = 0; c < active; c++) {
                List<Event> events;
                try { events = loaded[c].withdraw(1_000, "saque"); }
                catch (DomainException e) { refused++; pending--; continue; }
                try { s2.append("conta-4", loaded[c].version(), events); ok++; pending--; }
                catch (EventStore.ConcurrencyException e) { conflicts++; }   // recarrega na próxima rodada
            }
        }
        System.out.printf("  8 clientes concorrentes, 100 saques de R$ 10 numa conta com R$ 500: %d aceitos, %d recusados, %d conflitos resolvidos em %d rodadas, saldo final R$ %s%n",
                ok, refused, conflicts, rounds, money(r2.load("conta-4").balance()));
        System.out.println("  » Concorrência otimista: sem lock, quem chega atrasado descobre o conflito na gravação e decide de novo.");
    }

    /** Reconstruir 100 mil eventos a cada comando custa caro; snapshots resolvem. */
    /** Premissa do custo de leitura por evento num store real (não é medição). */
    static final int US_PER_EVENT = 10;

    static void scenario4_snapshots() {
        title("Cenário 4 — Snapshots: uma conta com 100 mil eventos");
        for (int every : new int[]{0, 1000}) {
            long[] now = {0};
            EventStore store = new EventStore(() -> now[0]);
            Repository repo = new Repository(store, every);
            repo.execute("conta-5", a -> a.openAccount("Fábio"));
            for (int i = 0; i < 100_000; i++) store.append("conta-5", store.version("conta-5"), List.of(new Depositado(100, "cashback")));
            repo.execute("conta-5", a -> a.deposit(100, "força um snapshot"));
            for (int i = 0; i < 500; i++) store.append("conta-5", store.version("conta-5"), List.of(new Depositado(100, "depois do snapshot")));
            Account loaded = repo.load("conta-5");
            long applied = loaded.eventsApplied;
            System.out.printf("  %-28s eventos aplicados por carga: %,7d · custo estimado a %d µs/evento: %,8.1f ms · saldo R$ %s%n",
                    every == 0 ? "sem snapshot:" : "snapshot a cada 1.000:", applied, US_PER_EVENT,
                    applied * US_PER_EVENT / 1000.0, money(loaded.balance()));
        }
        System.out.printf("  (premissa: %d µs por evento lido de um store real, entre desserializar e trazer do disco ou da rede)%n", US_PER_EVENT);
        System.out.println("  » Snapshot é cache do estado numa versão: carrega o snapshot e aplica só o que veio depois (aqui, 500).");
        System.out.println("    Na memória, 100 mil eventos ainda são rápidos; num store real, cada evento vem do disco ou da rede e");
        System.out.println("    precisa ser desserializado, e é esse custo que o snapshot evita a cada comando.");
        System.out.println("    Pode ser apagado e refeito a qualquer momento; a fonte da verdade continua sendo o log.");
    }

    /** O lado de leitura fica para trás: read-your-writes. */
    static void scenario5_projectionLag() {
        title("Cenário 5 — CQRS: a projeção de leitura atrasa em relação à escrita");
        long[] now = {0};
        EventStore store = new EventStore(() -> now[0]);
        Repository repo = new Repository(store, 0);
        Balances view = new Balances();
        Projector projector = new Projector(view);
        repo.execute("conta-6", a -> a.openAccount("Gabi"));
        repo.execute("conta-6", a -> a.deposit(10_000, "depósito"));
        projector.catchUp(store, 100);
        System.out.printf("  tela inicial (projeção): R$ %s%n", money(view.balance.get("conta-6")));
        long written = repo.execute("conta-6", a -> a.deposit(5_000, "pix"));
        System.out.printf("  Gabi faz um pix de R$ 50; o comando grava o evento na posição %d e responde \"ok\"%n", written);
        System.out.printf("  o app recarrega a tela imediatamente → projeção ainda em %d → mostra R$ %s   ← \"cadê meu pix?\"%n",
                projector.checkpoint, money(view.balance.get("conta-6")));
        System.out.println("  Estratégia: o comando devolve a posição; a consulta espera a projeção chegar nela.");
        while (projector.checkpoint < written) projector.catchUp(store, 1);
        System.out.printf("  projeção alcançou a posição %d → mostra R$ %s%n", projector.checkpoint, money(view.balance.get("conta-6")));
        System.out.println("  » Separar escrita e leitura deixa cada lado ser otimizado à vontade, mas a leitura passa a ser");
        System.out.println("    eventualmente consistente. Ou a interface lida com isso, ou espera pela posição do comando.");
    }

    /** Projeção com bug: corrige e reconstrói a partir do histórico. Projeção nova: nasce completa. */
    static void scenario6_rebuild() {
        title("Cenário 6 — Reconstruir projeções: 100 contas, 20 mil eventos, uma projeção com bug");
        long[] now = {0};
        EventStore store = new EventStore(() -> now[0]);
        Repository repo = new Repository(store, 0);
        Random rng = new Random(3);
        for (int c = 0; c < 100; c++) { String id = "c" + c; repo.execute(id, a -> a.openAccount("cliente " + id)); }
        for (int i = 0; i < 20_000; i++) {
            now[0] = i;                                                     // 20 mil ms = 20 "dias" de 1.000 ms
            String id = "c" + rng.nextInt(100);
            int kind = rng.nextInt(10);
            try {
                if (kind < 6) repo.execute(id, a -> a.deposit(1_000 + rng.nextInt(50_000), "depósito"));
                else if (kind < 9) repo.execute(id, a -> a.withdraw(500 + rng.nextInt(20_000), "compra"));
                else repo.execute(id, a -> a.withdraw(990, "tarifa mensal"));
            } catch (DomainException e) { /* saldo insuficiente: comando recusado */ }
        }
        Balances v1 = new Balances();
        v1.buggy = true;
        Projector p1 = new Projector(v1);
        p1.rebuild(store);
        System.out.printf("  projeção de saldos v1 (ignora saques de tarifa): %d de 100 contas divergem do lado de escrita%n", mismatches(v1, repo));
        v1.buggy = false;
        p1.rebuild(store);
        System.out.printf("  bug corrigido → apaga a projeção e reprocessa %,d eventos → %d contas divergem%n",
                store.lastSeq(), mismatches(v1, repo));
        DailyDeposits daily = new DailyDeposits();
        new Projector(daily).rebuild(store);
        System.out.printf("  projeção NOVA \"depósitos por dia\" (pedida hoje) já nasce com os %d dias de histórico: dia 0 = R$ %s, dia 19 = R$ %s%n",
                daily.perDay.size(), money(daily.perDay.get(0L)), money(daily.perDay.get(19L)));
        System.out.println("  » Num banco CRUD, um relatório novo só começaria a contar a partir de hoje. Aqui, o passado está todo lá.");
    }

    private static long mismatches(Balances view, Repository repo) {
        long n = 0;
        for (int c = 0; c < 100; c++) if (view.balance.getOrDefault("c" + c, 0L) != repo.load("c" + c).balance()) n++;
        return n;
    }

    /** Eventos antigos com outro formato continuam no store: upcasting na leitura. */
    static void scenario7_upcasting() {
        title("Cenário 7 — Evolução do schema: eventos de 2019 com outro formato");
        long[] now = {0};
        EventStore store = new EventStore(() -> now[0]);
        store.append("conta-7", 0, List.of(new ContaAberta("Hugo"), new DepositadoV1(123.45), new DepositadoV1(0.1)));
        store.append("conta-7", 3, List.of(new Depositado(1_000, "depósito novo")));
        System.out.println("  stream conta-7 como está gravado:");
        store.read("conta-7", 0).forEach(s -> System.out.printf("    v%d  %s%n", s.version(), s.event()));
        Account a = new Repository(store, 0).load("conta-7");
        System.out.printf("  carregado com upcasting: saldo R$ %s (123,45 + 0,10 + 10,00)%n", money(a.balance()));
        Statement st = new Statement();
        new Projector(st).rebuild(store);
        st.lines.get("conta-7").forEach(l -> System.out.println("    " + l));
        System.out.println("  » Eventos gravados nunca mudam. Um upcaster converte o formato antigo para o atual na leitura, e o");
        System.out.println("    resto do código só conhece a versão nova.");
    }
}
