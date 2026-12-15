package systemdesign.casestudies.exchange;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Estudo de caso: o motor de ordens de uma bolsa, em 9 cenários.
 * Acompanhe a saída junto com docs/casestudies/60-order-matching-engine.html.
 */
public class ExchangeDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_priceTime();
        scenario2_invariants();
        scenario3_structures();
        scenario4_sequencer();
        scenario5_replication();
        scenario6_risk();
        scenario7_circuitBreaker();
        scenario8_marketData();
        scenario9_allocation();
    }

    // =====================================================================================

    /** Um livro pequeno, ordem a ordem: preço primeiro, depois quem chegou antes. */
    static void scenario1_priceTime() {
        title("Cenário 1 — Prioridade preço-tempo, execução parcial e cancelamento");
        OrderBook book = new OrderBook();
        long[] seq = {0};
        String[] names = {"", "A", "B", "C", "D", "E", "F", "G", "H", "I", "J"};
        Book.Listener print = new Book.Listener() {
            public void onTrade(long m, long t, Order.Side s, long p, long q) {
                System.out.printf("      negócio: %d ações a %s (maker %s, agressor %s)%n", q, money(p), names[(int) m], names[(int) t]);
            }

            public void onRest(long id, long rem) {
                System.out.printf("      sobra de %s (%d) fica no livro%n", names[(int) id], rem);
            }

            public void onCancel(long id, long q) {
                System.out.printf("      %s: %d ações canceladas%n", names[(int) id], q);
            }
        };
        Object[][] seed = {{1, "SELL", 1002L, 100L}, {2, "SELL", 1002L, 200L}, {3, "SELL", 1003L, 200L}, {4, "SELL", 1005L, 500L},
                {5, "BUY", 1000L, 500L}, {6, "BUY", 999L, 300L}, {7, "BUY", 1000L, 200L}};
        for (Object[] s : seed) {
            Order o = new Order((int) s[0], Order.Side.valueOf((String) s[1]), Order.Type.LIMIT, (long) s[2], (long) s[3], 1);
            o.seq = ++seq[0];
            book.submit(o, Book.NONE);
        }
        System.out.println("  livro inicial (A chegou antes de B, E antes de G):");
        ladder(book, names);
        step(book, seq, print, names, new Order(8, Order.Side.BUY, Order.Type.LIMIT, 1003, 400, 1), "H compra 400 limitada a R$ 10,03");
        step(book, seq, print, names, new Order(9, Order.Side.SELL, Order.Type.MARKET, 0, 800, 1), "I vende 800 a mercado");
        step(book, seq, print, names, new Order(10, Order.Side.BUY, Order.Type.LIMIT, 1004, 300, 1), "J compra 300 limitada a R$ 10,04");
        System.out.println("  » F cancela o que sobrou da sua compra a R$ 9,99:");
        book.cancel(6, print);
        ladder(book, names);
        System.out.println("  » O preço do negócio é sempre o de quem estava no livro (maker): H pagou 10,02 e 10,03, não 10,03 em tudo.");
        System.out.println("  » No mesmo preço, a fila é FIFO: A antes de B, E antes de G. A sobra de J fica no livro; a de I (a mercado) seria cancelada.");
    }

    private static void step(OrderBook book, long[] seq, Book.Listener l, String[] names, Order o, String label) {
        System.out.println("  » " + label + ":");
        o.seq = ++seq[0];
        book.submit(o, l);
        ladder(book, names);
    }

    private static void ladder(OrderBook b, String[] names) {
        List<Map.Entry<Long, PriceLevel>> asks = new ArrayList<>(b.asks.entrySet());
        asks.sort(Map.Entry.comparingByKey(Comparator.reverseOrder()));
        for (Map.Entry<Long, PriceLevel> e : asks) System.out.printf("        venda  %s  %5d  %s%n", money(e.getKey()), e.getValue().total, queue(e.getValue(), names));
        System.out.printf("        ---- spread: %s ----%n", b.bestAsk() == Book.NO_ASK || b.bestBid() == Book.NO_BID ? "—" : money(b.bestAsk() - b.bestBid()));
        for (Map.Entry<Long, PriceLevel> e : b.bids.entrySet()) System.out.printf("        compra %s  %5d  %s%n", money(e.getKey()), e.getValue().total, queue(e.getValue(), names));
    }

    private static String queue(PriceLevel lv, String[] names) {
        StringBuilder sb = new StringBuilder("[");
        for (Order o = lv.head; o != null; o = o.next) sb.append(sb.length() > 1 ? " → " : "").append(names[(int) o.id]).append(':').append(o.remaining);
        return sb.append(']').toString();
    }

    // =====================================================================================

    /** Contabilidade independente do livro: quanto de cada ordem foi executado e cancelado. */
    static final class Acct implements Book.Listener {
        final long[] filled, canceled;
        long trades, volume, tradeHash = 0xcbf29ce484222325L;

        Acct(int maxId) {
            filled = new long[maxId + 1];
            canceled = new long[maxId + 1];
        }

        public void onTrade(long m, long t, Order.Side s, long p, long q) {
            filled[(int) m] += q;
            filled[(int) t] += q;
            trades++;
            volume += q;
            tradeHash = OrderBook.mix(OrderBook.mix(OrderBook.mix(OrderBook.mix(tradeHash, m), t), p), q);
        }

        public void onCancel(long id, long q) {
            canceled[(int) id] += q;
        }
    }

    static void scenario2_invariants() {
        title("Cenário 2 — Invariantes sob 2 milhões de comandos aleatórios");
        int n = 2_000_000;
        List<Command> log = Workload.generate(n, 7);
        int maxId = (int) log.stream().mapToLong(Command::orderId).max().orElse(0);
        long[] qty = new long[maxId + 1];
        long news = 0, cancels = 0, markets = 0;
        for (Command c : log) {
            if (c.kind() == Command.Kind.NEW) {
                qty[(int) c.orderId()] = c.qty();
                news++;
                if (c.type() == Order.Type.MARKET) markets++;
            } else cancels++;
        }
        OrderBook book = new OrderBook();
        Engine e = new Engine(book);
        Acct acct = new Acct(maxId);
        long crossed = 0, structural = 0, checks = 0;
        for (int i = 0; i < log.size(); i++) {
            e.apply(log.get(i), acct);
            if (book.bestBid() >= book.bestAsk()) crossed++;
            if (i % 20_000 == 0) {
                checks++;
                if (book.checkInvariants() != null) structural++;
            }
        }
        long conservation = 0;
        for (int id = 1; id <= maxId; id++) {
            Order o = book.byId.get((long) id);
            long resting = o == null ? 0 : o.remaining;
            if (qty[id] != acct.filled[id] + acct.canceled[id] + resting) conservation++;
        }
        System.out.printf("  %s comandos: %s ordens novas (%s a mercado), %s cancelamentos%n", fmt(n), fmt(news), fmt(markets), fmt(cancels));
        System.out.printf("  %s negócios, %s ações negociadas, %s ordens no livro no fim%n", fmt(acct.trades), fmt(acct.volume), fmt(book.restingOrders()));
        System.out.printf("  livro cruzado depois de algum comando: %d vezes%n", crossed);
        System.out.printf("  checagens estruturais (filas em ordem de chegada, totais, índice): %d de %d com problema%n", structural, checks);
        System.out.printf("  ordens em que quantidade ≠ executado + cancelado + no livro: %d de %s%n", conservation, fmt(maxId));

        // referência independente: lista ordenada, sem árvore nem filas por nível
        int refN = 200_000;
        OrderBook b1 = new OrderBook();
        NaiveBook b2 = new NaiveBook();
        Acct a1 = new Acct(maxId), a2 = new Acct(maxId);
        Engine e1 = new Engine(b1), e2 = new Engine(b2);
        for (int i = 0; i < refN; i++) {
            e1.apply(log.get(i), a1);
            e2.apply(log.get(i), a2);
        }
        System.out.printf("  contra a referência ingênua (%s comandos): %s × %s negócios, sequência de negócios %s, livro %s%n",
                fmt(refN), fmt(a1.trades), fmt(a2.trades), a1.tradeHash == a2.tradeHash ? "idêntica" : "DIFERENTE",
                b1.hash() == b2.hash() ? "idêntico" : "DIFERENTE");
        ArrayBook b3 = new ArrayBook(4096);
        Acct a3 = new Acct(maxId);
        Engine e3 = new Engine(b3);
        for (Command c : log) e3.apply(c, a3);
        System.out.printf("  contra o livro em array (%s comandos): sequência de negócios %s, livro %s%n", fmt(n),
                a3.tradeHash == acct.tradeHash ? "idêntica" : "DIFERENTE", b3.hash() == book.hash() ? "idêntico" : "DIFERENTE");
        System.out.println("  » Três implementações independentes produzem exatamente os mesmos negócios na mesma ordem.");
    }

    // =====================================================================================

    static void scenario3_structures() {
        title("Cenário 3 — Estruturas e custo por operação (elementos visitados por comando)");
        List<Command> log = Workload.generate(2_000_000, 11);
        List<Command> deep = deepBook(20_000, 100_000, 12);
        List<Command> logShort = log.subList(0, 200_000);
        System.out.printf("  %-34s %16s %16s%n", "", "livro raso", "livro fundo");
        System.out.printf("  %-34s %16s %16s%n", "", "(2 mi comandos)", "(+20 mil ordens)");
        double[] naive = {perCommand(new NaiveBook(), logShort), perCommand(new NaiveBook(), deep)};
        double[] tree = {perCommand(new OrderBook(), log), perCommand(new OrderBook(), deep)};
        double[] arr = {perCommand(new ArrayBook(4096), log), perCommand(new ArrayBook(4096), deep)};
        NaiveBook probe = new NaiveBook();
        Engine pe = new Engine(probe);
        for (Command c : deep) pe.apply(c, Book.NONE);
        OrderBook probeT = new OrderBook();
        Engine pt = new Engine(probeT);
        for (Command c : deep) pt.apply(c, Book.NONE);
        System.out.printf("  %-34s %16s %16s%n", "listas ordenadas (ingênuo)", one(naive[0]), one(naive[1]));
        System.out.printf("  %-34s %16s %16s%n", "mapa ordenado + filas + índice", one(tree[0]), one(tree[1]));
        System.out.printf("  %-34s %16s %16s%n", "array por tick + filas + índice", one(arr[0]), one(arr[1]));
        System.out.println("  (o ingênuo no livro raso roda 200 mil comandos; cada busca no mapa conta a altura da árvore)");
        System.out.printf("  livro fundo: o ingênuo percorreu %s elementos no total; ordens no livro no fim: %s%n",
                fmt(probe.steps()), fmt(probeT.restingOrders()));
        System.out.printf("  níveis de preço no livro fundo: %s compra, %s venda%n", fmt(probeT.bids.size()), fmt(probeT.asks.size()));
        System.out.println("  » O ingênuo depende do tamanho do livro (inserir e cancelar andam pela lista). Os outros dois não.");
        System.out.println("  » Poucas dezenas de elementos por comando cabem em nanossegundos: o gargalo de uma bolsa raramente é o matching.");
    }

    private static double perCommand(Book book, List<Command> log) {
        Engine e = new Engine(book);
        for (Command c : log) e.apply(c, Book.NONE);
        return book.steps() / (double) log.size();
    }

    private static String one(double v) {
        return String.format("%,.1f", v);
    }

    /** Pré-carrega o livro com ordens passivas espalhadas (até R$ 2,00 do preço) e depois roda a carga normal. */
    static List<Command> deepBook(int prefill, int ops, long seed) {
        Random rnd = new Random(seed);
        List<Command> out = new ArrayList<>();
        long id = 10_000_000;
        for (int i = 0; i < prefill; i++) {
            Order.Side s = rnd.nextBoolean() ? Order.Side.BUY : Order.Side.SELL;
            long off = 31 + rnd.nextInt(170);
            out.add(Command.order(out.size() + 1, id++, s, Order.Type.LIMIT, s == Order.Side.BUY ? 1000 - off : 1000 + off, 100, 1));
        }
        for (Command c : Workload.generate(ops, seed)) out.add(c.withSeq(out.size() + 1));
        return out;
    }

    // =====================================================================================

    static void scenario4_sequencer() {
        title("Cenário 4 — Sem sequenciador, cada réplica vê uma ordem diferente");
        List<Command> sent = Workload.generate(3_000, 21);
        Random rnd = new Random(5);
        double[] sendAt = new double[sent.size()];
        for (int i = 0; i < sent.size(); i++) sendAt[i] = i * 20.0;      // µs: duas portas enviam a cada 20 µs
        double[] r1 = arrivals(sendAt, rnd), r2 = arrivals(sendAt, rnd), seqArr = arrivals(sendAt, rnd);
        int maxId = (int) sent.stream().mapToLong(Command::orderId).max().orElse(0);
        Acct a1 = new Acct(maxId), a2 = new Acct(maxId);
        OrderBook b1 = run(order(sent, r1), a1), b2 = run(order(sent, r2), a2);
        int diff = 0;
        for (int id = 1; id <= maxId; id++) if (a1.filled[id] != a2.filled[id]) diff++;
        System.out.println("  3.000 comandos de duas portas, rede com atraso médio de 100 µs (exponencial)");
        System.out.printf("  sem sequenciador: réplica 1 com %s negócios, réplica 2 com %s; %d ordens com execução diferente; livros %s%n",
                fmt(a1.trades), fmt(a2.trades), diff, b1.hash() == b2.hash() ? "iguais" : "DIFERENTES");
        Integer[] pos = sortedIndexes(seqArr);
        List<Command> logged = new ArrayList<>();
        for (int i : pos) logged.add(sent.get(i).withSeq(logged.size() + 1));
        Acct a3 = new Acct(maxId), a4 = new Acct(maxId);
        OrderBook b3 = run(logged, a3), b4 = run(logged, a4);
        int inv = 0, maxSeen = -1;
        for (int i : pos) { if (i < maxSeen) inv++; maxSeen = Math.max(maxSeen, i); }
        System.out.printf("  com sequenciador: as duas réplicas aplicam o mesmo log → %s × %s negócios, livros %s%n",
                fmt(a3.trades), fmt(a4.trades), b3.hash() == b4.hash() ? "iguais" : "DIFERENTES");
        System.out.printf("  no log, %s de 3.000 comandos entraram depois de um que foi enviado mais tarde (a rede embaralhou)%n", fmt(inv));
        System.out.println("  » Justiça é definida num ponto só: a ordem de chegada ao sequenciador. Todos concordam com ela.");
        System.out.println("  » Paralelizar o matching com locks faria a ordem depender do escalonador da CPU: cada execução, um resultado.");
    }

    private static double[] arrivals(double[] sendAt, Random rnd) {
        double[] a = new double[sendAt.length];
        for (int i = 0; i < a.length; i++) a[i] = sendAt[i] - Math.log(1 - rnd.nextDouble()) * 100;
        return a;
    }

    private static Integer[] sortedIndexes(double[] arrival) {
        Integer[] idx = new Integer[arrival.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        Arrays.sort(idx, Comparator.comparingDouble(i -> arrival[i]));
        return idx;
    }

    private static List<Command> order(List<Command> cmds, double[] arrival) {
        List<Command> out = new ArrayList<>();
        for (int i : sortedIndexes(arrival)) out.add(cmds.get(i));
        return out;
    }

    private static OrderBook run(List<Command> log, Book.Listener l) {
        OrderBook b = new OrderBook();
        Engine e = new Engine(b);
        long s = 0;
        for (Command c : log) e.apply(c.withSeq(++s), l);
        return b;
    }

    // =====================================================================================

    static void scenario5_replication() {
        title("Cenário 5 — Réplica quente, snapshot e recuperação");
        int n = 2_000_000;
        List<Command> log = Workload.generate(n, 31);
        Engine primary = new Engine(new OrderBook()), replica = new Engine(new OrderBook()), arrayReplica = new Engine(new ArrayBook(4096));
        int compared = 0, equal = 0;
        TreeMap<Long, List<Order>> snapshots = new TreeMap<>();
        for (int i = 0; i < 1_900_000; i++) {
            Command c = log.get(i);
            primary.apply(c, Book.NONE);
            replica.apply(c, Book.NONE);
            arrayReplica.apply(c, Book.NONE);
            if ((i + 1) % 100_000 == 0) {
                compared++;
                long h = primary.book.hash();
                if (h == replica.book.hash() && h == arrayReplica.book.hash()) equal++;
            }
            if ((i + 1) % 250_000 == 0) snapshots.put(c.seq(), ((OrderBook) primary.book).snapshot());
        }
        System.out.printf("  primária e duas réplicas (uma com outra estrutura de livro) comparadas a cada 100 mil comandos: %d de %d iguais%n", equal, compared);
        long crashAt = 1_900_000;
        Map.Entry<Long, List<Order>> snap = snapshots.floorEntry(crashAt);
        Engine fromSnap = new Engine(OrderBook.restore(snap.getValue()));
        for (int i = (int) (long) snap.getKey(); i < crashAt; i++) fromSnap.apply(log.get(i), Book.NONE);
        Engine full = new Engine(new OrderBook());
        for (int i = 0; i < crashAt; i++) full.apply(log.get(i), Book.NONE);
        long h = primary.book.hash();
        System.out.printf("  a primária cai no comando %s:%n", fmt(crashAt));
        System.out.printf("    réplica quente: já está no mesmo estado, assume na hora%n");
        long fromSnapWork = snap.getValue().size() + (crashAt - snap.getKey());
        System.out.printf("    do snapshot do comando %s (%s ordens) + %s comandos do log: livro %s%n",
                fmt(snap.getKey()), fmt(snap.getValue().size()), fmt(crashAt - snap.getKey()), fromSnap.book.hash() == h ? "idêntico" : "DIFERENTE");
        System.out.printf("    do zero, reaplicando %s comandos: livro %s%n", fmt(crashAt), full.book.hash() == h ? "idêntico" : "DIFERENTE");
        System.out.printf("    trabalho para voltar: %s itens (ordens restauradas + comandos) contra %s, %.1f× menos%n",
                fmt(fromSnapWork), fmt(crashAt), crashAt / (double) fromSnapWork);
        System.out.println("  » O log é a fonte da verdade (event sourcing, exemplo 16); o livro é uma consequência dele.");
        System.out.println("  » A ordem só é confirmada ao cliente depois de gravada no log replicado, como no commit do Raft (exemplo 11).");
    }

    // =====================================================================================

    /** Controles pré-negociação, antes do sequenciador: ordem recusada nem entra no log. */
    static final class RiskGate {
        final long maxQty, collarBp, creditLimit;
        final long[] reserved = new long[10];
        long reference;
        int rejectedQty, rejectedCollar, rejectedCredit;

        RiskGate(long maxQty, long collarBp, long creditLimit, long reference) {
            this.maxQty = maxQty;
            this.collarBp = collarBp;
            this.creditLimit = creditLimit;
            this.reference = reference;
        }

        Order check(Order o) {
            if (o.qty > maxQty) { rejectedQty++; return null; }
            long lo = reference * (10_000 - collarBp) / 10_000, hi = reference * (10_000 + collarBp) / 10_000;
            if (o.type == Order.Type.MARKET) {            // a mercado vira limitada na borda do colar (proteção)
                return new Order(o.id, o.side, Order.Type.LIMIT, o.side == Order.Side.BUY ? hi : lo, o.qty, o.account);
            }
            if (o.price < lo || o.price > hi) { rejectedCollar++; return null; }
            if (o.side == Order.Side.BUY) {
                long notional = o.price * o.qty;
                if (reserved[o.account] + notional > creditLimit) { rejectedCredit++; return null; }
                reserved[o.account] += notional;
            }
            return o;
        }
    }

    static OrderBook seededBook(long[] seq) {
        OrderBook b = new OrderBook();
        long id = 1_000;
        for (int i = 1; i <= 100; i++) {
            Order bid = new Order(id++, Order.Side.BUY, Order.Type.LIMIT, 1000 - i + 1 - 1, 1_000, 9);
            bid.seq = ++seq[0];
            b.submit(bid, Book.NONE);
            Order ask = new Order(id++, Order.Side.SELL, Order.Type.LIMIT, 1000 + i, 1_000, 9);
            ask.seq = ++seq[0];
            b.submit(ask, Book.NONE);
        }
        return b;
    }

    static void scenario6_risk() {
        title("Cenário 6 — Risco pré-negociação: o dedo gordo e o limite de crédito");
        System.out.println("  livro: 100 níveis de compra de R$ 9,99 a R$ 9,00 e de venda de R$ 10,01 a R$ 11,00, 1.000 ações cada");
        for (boolean gate : new boolean[]{false, true}) {
            System.out.printf("  %s:%n", gate ? "com o portão de risco (máx. 10 mil ações, colar de ±5%)" : "sem portão de risco");
            Order[] tests = {new Order(1, Order.Side.SELL, Order.Type.MARKET, 0, 200_000, 2),     // queria 2.000
                    new Order(2, Order.Side.SELL, Order.Type.LIMIT, 100, 5_000, 3)};              // queria R$ 10,00, digitou R$ 1,00
            String[] what = {"venda a mercado de 200.000 (queria 2.000)", "venda limitada de 5.000 a R$ 1,00 (queria R$ 10,00)"};
            for (int k = 0; k < tests.length; k++) {
                long[] seq = {0};
                OrderBook b = seededBook(seq);                 // cada teste num livro novo
                long[] vol = {0}, min = {Long.MAX_VALUE}, canceled = {0};
                Book.Listener l = new Book.Listener() {
                    public void onTrade(long m, long t, Order.Side s, long p, long q) { vol[0] += q; min[0] = Math.min(min[0], p); }
                    public void onCancel(long id, long q) { canceled[0] += q; }
                };
                String r = submitWith(b, gate ? new RiskGate(10_000, 500, 100_000_00L, 1000) : null, tests[k].copyResting(), seq, l);
                System.out.printf("    %s: %s%s%n", what[k], r, vol[0] == 0 ? "" : String.format(" → %s ações executadas, preço até %s (%.1f%%)%s",
                        fmt(vol[0]), money(min[0]), 100.0 * (min[0] - 999) / 999, canceled[0] > 0 ? ", " + fmt(canceled[0]) + " canceladas por falta de compradores" : ""));
            }
        }
        RiskGate rg = new RiskGate(10_000, 500, 100_000_00L, 1000);
        int accepted = 0;
        for (int i = 0; i < 50; i++) {
            Order o = rg.check(new Order(100 + i, Order.Side.BUY, Order.Type.LIMIT, 995, 500, 4));
            if (o != null) accepted++;
        }
        System.out.printf("  conta com limite de R$ 100.000 manda 50 compras de 500 a R$ 9,95: %d aceitas, %d recusadas por crédito%n", accepted, rg.rejectedCredit);
        System.out.println("  » O risco é checado ANTES do sequenciador: uma ordem recusada nem entra no log nem toca o livro.");
        System.out.println("  » A venda a R$ 1,00 não sai a R$ 1,00: casa com os compradores do livro, do melhor preço para o pior (aqui, de 9,99 a 9,95).");
        System.out.println("    O estrago depende da profundidade: num livro raso, ela desceria até onde houvesse comprador.");
    }

    private static String submitWith(OrderBook b, RiskGate rg, Order o, long[] seq, Book.Listener l) {
        Order toSend = rg == null ? o : rg.check(o);
        if (toSend == null) return "RECUSADA pelo portão";
        toSend.seq = ++seq[0];
        b.submit(toSend, l);
        return toSend.type != o.type ? "aceita como limitada a " + money(toSend.price) : "aceita";
    }

    // =====================================================================================

    static void scenario7_circuitBreaker() {
        title("Cenário 7 — Pânico: circuit breaker e leilão de reabertura");
        Random rnd = new Random(77);
        List<Order> panic = new ArrayList<>(), after = new ArrayList<>();
        long id = 1;
        for (int i = 0; i < 150; i++) panic.add(new Order(id++, Order.Side.SELL, Order.Type.MARKET, 0, 1_000, 5));
        for (int i = 0; i < 120; i++) after.add(new Order(id++, Order.Side.BUY, Order.Type.LIMIT, 955 + rnd.nextInt(45), 500, 6));    // compradores atraídos pela queda
        for (int i = 0; i < 60; i++) after.add(new Order(id++, Order.Side.SELL, Order.Type.LIMIT, 940 + rnd.nextInt(50), 500, 7));    // vendedores que restam
        for (boolean breaker : new boolean[]{false, true}) {
            long[] seq = {0};
            OrderBook b = seededBook(seq);
            long[] min = {Long.MAX_VALUE}, trades = {0}, vol = {0}, canceled = {0};
            Book.Listener l = new Book.Listener() {
                public void onTrade(long m, long t, Order.Side s, long p, long q) { min[0] = Math.min(min[0], p); trades[0]++; vol[0] += q; }
                public void onCancel(long id, long q) { canceled[0] += q; }
            };
            long band = 999 * 97 / 100;                   // −3% da referência
            int haltedAfter = -1;
            for (int i = 0; i < panic.size(); i++) {
                Order o = panic.get(i);
                Order send = breaker ? new Order(o.id, o.side, Order.Type.LIMIT, band, o.qty, o.account) : o;
                send.seq = ++seq[0];
                b.submit(send, l);
                if (breaker && b.bestBid() < band) { haltedAfter = i + 1; break; }   // o próximo negócio sairia fora da banda
            }
            if (!breaker) {
                System.out.printf("  sem breaker: 150 vendas a mercado de 1.000 varrem as 100 mil ações de compra; mínimo %s (%.1f%%), %s negócios;%n",
                        money(min[0]), 100.0 * (min[0] - 999) / 999, fmt(trades[0]));
                System.out.printf("    sem mais compradores, %s ações das vendas a mercado são canceladas; melhor compra depois: %s%n",
                        fmt(canceled[0]), money(b.bestBid()));
                continue;
            }
            int left = panic.size() - haltedAfter;
            long tradesBefore = trades[0];
            b.halted = true;
            int withdrew = 0;
            for (int i = haltedAfter; i < panic.size(); i++) {                // o resto do pânico entra no leilão como limitada na banda
                Order o = panic.get(i);
                Order c = new Order(o.id, o.side, Order.Type.LIMIT, band, o.qty, o.account);
                c.seq = ++seq[0];
                b.submit(c, l);
            }
            for (int i = haltedAfter; i < panic.size(); i++) {                // com tempo para pensar, 2 de cada 3 desistem
                if (i % 3 != 0 && b.cancel(panic.get(i).id, l)) withdrew++;
            }
            for (Order o : after) { Order c = o.copyResting(); c.seq = ++seq[0]; b.submit(c, l); }
            long tradesHalt = trades[0];
            OrderBook.Auction a = b.uncross(band, l);
            System.out.printf("  com breaker de ±3%%: para em %s depois de %d vendas (mínimo %s, %s negócios)%n",
                    money(band), haltedAfter, money(min[0]), fmt(tradesBefore));
            System.out.printf("    durante a pausa: %d vendas restantes entram sem casar e %d delas são canceladas; chegam %d ordens novas (%d negócios na pausa)%n",
                    left, withdrew, after.size(), tradesHalt - tradesBefore);
            System.out.printf("    leilão de reabertura: preço único %s, %s ações (demanda %s, oferta %s nesse preço); livro depois: %s × %s, %s%n",
                    money(a.price()), fmt(a.volume()), fmt(a.buyAtPrice()), fmt(a.sellAtPrice()), money(b.bestBid()), money(b.bestAsk()),
                    b.checkInvariants() == null ? "sem cruzar" : b.checkInvariants());
        }
        System.out.println("  » O breaker limitou a queda a −3% (contra −9,9%) e deu tempo: a maioria das vendas restantes desistiu.");
        System.out.println("  » A pausa troca \"quem for mais rápido\" por \"todos ao mesmo preço\": o leilão acha o preço que executa mais volume.");
    }

    // =====================================================================================

    static void scenario8_marketData() {
        title("Cenário 8 — Market data: o topo do livro para assinantes lentos");
        List<Command> log = Workload.generate(2_000_000, 41);
        OrderBook b = new OrderBook();
        Engine e = new Engine(b);
        long[] trades = {0};
        Book.Listener l = (m, t, s, p, q) -> trades[0]++;
        List<Double> updates = new ArrayList<>();
        long lastBid = Book.NO_BID, lastAsk = Book.NO_ASK, lastBidQty = -1, lastAskQty = -1;
        double rate = 200_000;                              // comandos por segundo
        for (Command c : log) {
            e.apply(c, l);
            long bb = b.bestBid(), ba = b.bestAsk();
            long bq = bb == Book.NO_BID ? 0 : b.bids.firstEntry().getValue().total, aq = ba == Book.NO_ASK ? 0 : b.asks.firstEntry().getValue().total;
            if (bb != lastBid || ba != lastAsk || bq != lastBidQty || aq != lastAskQty) {
                updates.add(c.seq() / rate * 1e6);           // µs
                lastBid = bb; lastAsk = ba; lastBidQty = bq; lastAskQty = aq;
            }
        }
        double secs = log.size() / rate;
        System.out.printf("  %s comandos a %s/s (%.0f s): %s mudanças no topo do livro (%s/s) e %s negócios%n",
                fmt(log.size()), fmt((long) rate), secs, fmt(updates.size()), fmt((long) (updates.size() / secs)), fmt(trades[0]));
        System.out.printf("  para 1.000 assinantes, mandar cada mudança a cada um: %s mensagens/s%n", fmt((long) (updates.size() / secs * 1000)));
        double service = 50;                                // µs por mensagem: assinante que processa 20 mil/s
        double finish = 0, maxAge = 0, sumAge = 0;
        for (double t : updates) { finish = Math.max(finish, t) + service; double age = finish - t; maxAge = Math.max(maxAge, age); sumAge += age; }
        System.out.printf("  assinante lento (20 mil msgs/s), fila sem limite: termina %.1f s depois do fim; atraso médio %.1f s, máximo %.1f s%n",
                (finish - secs * 1e6) / 1e6, sumAge / updates.size() / 1e6, maxAge / 1e6);
        double free = 0;
        int processed = 0, i = 0;
        double maxAgeC = 0, sumAgeC = 0;
        while (i < updates.size()) {
            double t = Math.max(free, updates.get(i));
            int j = i;
            while (j + 1 < updates.size() && updates.get(j + 1) <= t) j++;           // só a mais recente interessa
            double done = t + service, age = done - updates.get(j);
            maxAgeC = Math.max(maxAgeC, age);
            sumAgeC += age;
            processed++;
            free = done;
            i = j + 1;
        }
        System.out.printf("  com conflation (guarda só o topo mais recente): processa %s de %s, atraso médio %.0f µs, máximo %.0f µs%n",
                fmt(processed), fmt(updates.size()), sumAgeC / processed, maxAgeC);
        System.out.println("  » Para o topo do livro, a mensagem velha não serve para nada: substituir é melhor que enfileirar.");
        System.out.println("  » Negócios não podem ser descartados: esses vão por um canal com sequência e recuperação de lacunas.");
    }

    // =====================================================================================

    /** Onde os negócios de cada ordem são guardados na variante que aloca (campo, para o lambda poder trocar a lista). */
    /** Premissa do cálculo de lixo do cenário 9 (não é medição): bytes por objeto criado no caminho quente. */
    static final int BYTES_PER_OBJECT = 32;

    static void scenario9_allocation() {
        title("Cenário 9 — A cauda por comando: estrutura e alocação (contado, não cronometrado)");
        List<Command> log = Workload.generate(2_000_000, 51);
        System.out.printf("  %-34s %8s %8s %8s %8s   (elementos visitados por comando)%n", "", "p50", "p99", "p99,9", "máx.");
        Book[] books = {new OrderBook(), new ArrayBook(4096)};
        String[] labels = {"mapa ordenado + filas + índice", "array por tick + filas + índice"};
        long trades = 0;
        for (int v = 0; v < 2; v++) {
            Book book = books[v];
            Engine e = new Engine(book);
            long[] cost = new long[log.size()];
            long[] n = {0};
            Book.Listener count = (m, t, s, p, q) -> n[0]++;
            for (int i = 0; i < log.size(); i++) {
                long before = book.steps();
                e.apply(log.get(i), count);
                cost[i] = book.steps() - before;
            }
            trades = n[0];
            Arrays.sort(cost);
            System.out.printf("  %-34s %8d %8d %8d %8d%n", labels[v], cost[cost.length / 2], cost[(int) (cost.length * 0.99)],
                    cost[(int) (cost.length * 0.999)], cost[cost.length - 1]);
        }
        long objects = log.size() + trades;                        // uma lista por comando + um objeto por negócio
        System.out.printf("  lista de negócios por ordem: %s objetos em %s comandos (≈ %s MB de lixo a %d bytes por objeto)%n",
                fmt(objects), fmt(log.size()), fmt(objects * BYTES_PER_OBJECT / 1_000_000), BYTES_PER_OBJECT);
        System.out.println("  eventos primitivos (o Listener recebe números): 0 objetos no caminho quente");
        System.out.println("  » A mediana é de poucos elementos; a cauda vem das ordens que varrem vários níveis e das buscas pelo próximo nível.");
        System.out.println("  » Todo objeto criado por comando vira coleta depois; numa execução de horas, isso é pausa no p99,9.");
        System.out.println("  » Por isso motores reais pré-alocam tudo (ordens, eventos, ring buffer) e evitam criar objetos no caminho quente.");
    }

    // ---------- formatação ----------

    static String money(long ticks) {
        if (ticks == Book.NO_BID || ticks == Book.NO_ASK) return "—";
        return String.format("R$ %d,%02d", ticks / 100, Math.abs(ticks % 100));
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
