package systemdesign.partitioning.crdt;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.crdt.Counters.GCounter;
import systemdesign.partitioning.crdt.Counters.PNCounter;
import systemdesign.partitioning.crdt.Registers.LwwRegister;
import systemdesign.partitioning.crdt.Registers.MvRegister;
import systemdesign.partitioning.crdt.Sets.OrSet;
import systemdesign.partitioning.crdt.Sets.TwoPSet;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Demo de CRDTs em 7 cenários.
 * Acompanhe a saída junto com docs/partitioning/26-crdts.html.
 */
public class CrdtDemo {

    static final List<String> R3 = List.of("A", "B", "C");

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_counters();
        scenario2_invariants();
        scenario3_registers();
        scenario4_sets();
        scenario5_cart();
        scenario6_properties();
        scenario7_cost();
    }

    /** Três réplicas contam curtidas sem coordenação, numa rede que perde e duplica mensagens. */
    static void scenario1_counters() {
        title("Cenário 1 — Contar curtidas em 3 réplicas sem coordenação (rede perde 5% e duplica 10%)");
        Random rnd = new Random(1);
        int rounds = 500;
        long truth = 0;
        Map<String, Long> lwwVal = new HashMap<>(), lwwTs = new HashMap<>(), maxVal = new HashMap<>(), opVal = new HashMap<>(), pending = new HashMap<>();
        Map<String, GCounter> g = new HashMap<>();
        for (String r : R3) {
            lwwVal.put(r, 0L); lwwTs.put(r, 0L); maxVal.put(r, 0L); opVal.put(r, 0L); pending.put(r, 0L); g.put(r, new GCounter());
        }
        long msgs = 0, lost = 0, dups = 0;
        for (int t = 1; t <= rounds + 40; t++) {
            for (String r : R3) {
                int likes = t <= rounds ? rnd.nextInt(5) : 0;      // depois da rodada 500, só sincroniza
                truth += likes;
                lwwVal.merge(r, (long) likes, Long::sum); lwwTs.put(r, (long) t * 10 + R3.indexOf(r));
                maxVal.merge(r, (long) likes, Long::sum);
                opVal.merge(r, (long) likes, Long::sum); pending.merge(r, (long) likes, Long::sum);
                if (likes > 0) g.get(r).increment(r, likes);
            }
            for (String from : R3) {
                String to = R3.get((R3.indexOf(from) + 1 + rnd.nextInt(2)) % 3);
                long delta = pending.put(from, 0L);
                String other = R3.stream().filter(x -> !x.equals(from) && !x.equals(to)).findFirst().orElseThrow();
                int copies = rnd.nextDouble() < 0.05 ? 0 : rnd.nextDouble() < 0.10 ? 2 : 1;
                msgs++;
                if (copies == 0) lost++;
                if (copies == 2) dups++;
                for (int c = 0; c < copies; c++) {
                    // ingênuo 1: valor com timestamp, fica o mais recente (LWW de um inteiro)
                    if (lwwTs.get(from) > lwwTs.get(to)) { lwwVal.put(to, lwwVal.get(from)); lwwTs.put(to, lwwTs.get(from)); }
                    // ingênuo 2: fica o maior valor
                    maxVal.put(to, Math.max(maxVal.get(to), maxVal.get(from)));
                    // ingênuo 3: manda "+delta" (operação) para as duas outras réplicas
                    opVal.merge(to, delta, Long::sum);
                    opVal.merge(other, delta, Long::sum);
                    // G-Counter: manda o estado inteiro, merge por máximo de cada entrada
                    g.put(to, g.get(to).merge(g.get(from)));
                }
            }
        }
        System.out.printf("  %s curtidas de verdade · %s mensagens: %s perdidas, %s duplicadas%n", fmt(truth), fmt(msgs), fmt(lost), fmt(dups));
        System.out.printf("  %-40s %10s %10s %10s%n", "estratégia", "réplica A", "réplica B", "réplica C");
        row("inteiro com last-writer-wins", lwwVal, truth);
        row("inteiro, fica o maior", maxVal, truth);
        row("manda \"+n\" (operação) a cada réplica", opVal, truth);
        Map<String, Long> gv = new HashMap<>();
        g.forEach((r, c) -> gv.put(r, c.value()));
        row("G-Counter (estado, merge por máximo)", gv, truth);
        System.out.println("  G-Counter na réplica A: " + g.get("A").counts);
        System.out.println("  » LWW e máximo guardam o total de UMA réplica e jogam fora o das outras.");
        System.out.println("  » Mandar operações exige entrega exatamente uma vez: perdas somem, duplicatas contam duas vezes.");
        System.out.println("  » O G-Counter guarda a contagem de cada réplica separada. Perder ou repetir um estado não estraga nada:");
        System.out.println("    o próximo que chegar traz tudo de novo, e o máximo ignora o que já foi visto.");
    }

    static void row(String label, Map<String, Long> v, long truth) {
        StringBuilder sb = new StringBuilder(String.format("  %-40s", label));
        for (String r : R3) sb.append(String.format(" %10s", fmt(v.get(r))));
        long a = v.get("A");
        sb.append(a == truth && v.get("B") == truth && v.get("C") == truth ? "   exato nas 3" : String.format("   erro em A: %+d", a - truth));
        System.out.println(sb);
    }

    /** PN-Counter converge, mas não protege uma regra global como "estoque >= 0". */
    static void scenario2_invariants() {
        title("Cenário 2 — PN-Counter e o limite do sem coordenação: o último item do estoque");
        PNCounter a = new PNCounter();
        a.add("A", 1);                                  // estoque = 1
        PNCounter b = a.copy();
        System.out.println("  estoque inicial (A e B sincronizadas): " + a.value());
        System.out.println("  rede partida. Em A, um cliente compra: A confere 1 > 0 e decrementa");
        if (a.value() > 0) a.add("A", -1);
        System.out.println("  em B, outro cliente compra: B também confere 1 > 0 e decrementa");
        if (b.value() > 0) b.add("B", -1);
        PNCounter m = a.merge(b);
        System.out.printf("  depois do merge: P=%s N=%s → estoque = %d%n", m.p.counts, m.n.counts, m.value());
        System.out.println("  » As duas réplicas convergem para o mesmo número, e ele está errado para o negócio: vendeu 2 de 1.");
        System.out.println("  » Convergir não é respeitar invariantes. \"Nunca abaixo de zero\" precisa de coordenação");
        System.out.println("    (consenso do exemplo 11, ou reservar cotas por réplica, como os \"bounded counters\").");
    }

    /** Relógio atrasado: o LWW perde a escrita mais nova; o MV-Register detecta concorrência. */
    static void scenario3_registers() {
        title("Cenário 3 — LWW-Register × MV-Register (o relógio de B está 5 s atrasado)");
        LwwRegister la = new LwwRegister(), lb;
        MvRegister ma = new MvRegister(), mb;
        long skewB = -5_000;
        la.set("Rua das Flores, 10", 1_000, "A");
        ma.set("Rua das Flores, 10", "A");
        lb = la.copy();
        mb = ma.copy();
        System.out.println("  t=1,0 s  A grava \"Rua das Flores, 10\" · sincroniza com B");
        lb.set("Av. Brasil, 200", 4_000 + skewB, "B");
        mb.set("Av. Brasil, 200", "B");
        System.out.println("  t=4,0 s  B, que já viu o endereço de A, grava \"Av. Brasil, 200\" (relógio de B marca -1,0 s)");
        LwwRegister lm = la.merge(lb);
        MvRegister mm = ma.merge(mb);
        System.out.printf("  merge:  LWW = %s   ← a escrita MAIS NOVA perdeu (timestamp -1000 < 1000)%n", lm.value);
        System.out.printf("          MV  = %s   ← B viu A antes de escrever: a versão dele domina%n", mm.read());
        System.out.println();
        LwwRegister ca = lm.copy(), cb = lm.copy();
        MvRegister xa = mm.copy(), xb = mm.copy();
        ca.set("Rua Nova, 1", 6_000, "A");
        xa.set("Rua Nova, 1", "A");
        cb.set("Rua Velha, 2", 6_200 + skewB, "B");
        xb.set("Rua Velha, 2", "B");
        System.out.println("  t=6,0 s  rede partida: A grava \"Rua Nova, 1\" e B grava \"Rua Velha, 2\" (nenhum viu o outro)");
        System.out.printf("  merge:  LWW = %s   ← escolhe um pelo relógio, e o outro some sem aviso%n", ca.merge(cb).value);
        System.out.printf("          MV  = %s   ← guarda os dois (siblings): a aplicação decide%n", xa.merge(xb).read());
        System.out.println("  » LWW é um CRDT (sempre converge), mas \"o último\" é o do relógio, não o da realidade.");
        System.out.println("  » O MV-Register usa version vectors (exemplo 10) e só descarta o que foi de fato sobrescrito.");
    }

    /** 2P-Set não deixa re-adicionar; OR-Set resolve, e add vence remove concorrente. */
    static void scenario4_sets() {
        title("Cenário 4 — Conjuntos: 2P-Set × OR-Set (lista de compras)");
        TwoPSet t = new TwoPSet();
        t.add("leite");
        t.remove("leite");
        t.add("leite");
        OrSet o = new OrSet();
        o.add("A", "leite");
        o.remove("leite");
        o.add("A", "leite");
        System.out.println("  adiciona leite, remove leite, adiciona leite de novo:");
        System.out.printf("    2P-Set: %s   ← o tombstone de \"leite\" é para sempre%n", t.elements());
        System.out.printf("    OR-Set: %s   ← o segundo add tem uma tag nova, que o remove não apagou%n", o.elements());
        System.out.printf("    tags do OR-Set: %s · tombstones: %s%n", o.adds, o.tombstones);
        System.out.println();
        TwoPSet ta = new TwoPSet();
        ta.add("pão");
        TwoPSet tb = ta.copy();
        OrSet oa = new OrSet();
        oa.add("A", "pão");
        OrSet ob = oa.copy();
        tb.remove("pão");
        ob.remove("pão");
        ta.add("pão");
        oa.add("A", "pão");
        System.out.println("  concorrente: B remove \"pão\" enquanto A adiciona \"pão\" de novo (lembrou que faltou)");
        System.out.printf("    2P-Set: %s   ← remove vence%n", ta.merge(tb).elements());
        System.out.printf("    OR-Set: %s   ← add vence: B só removeu a tag que tinha visto (%s)%n", oa.merge(ob).elements(), ob.tombstones);
        System.out.println("  » Quem vence num conflito add × remove é uma escolha de projeto, e cada tipo de CRDT fixa uma.");
    }

    /** O carrinho do Dynamo: três jeitos de juntar dois carrinhos editados em réplicas separadas. */
    static void scenario5_cart() {
        title("Cenário 5 — O carrinho de compras do Dynamo: duas réplicas editam o mesmo carrinho na partição");
        Set<String> start = new TreeSet<>(List.of("livro", "caneta"));
        // A: adiciona mochila, remove caneta. B: adiciona caderno, remove livro.
        Set<String> cartA = new TreeSet<>(start), cartB = new TreeSet<>(start);
        cartA.add("mochila"); cartA.remove("caneta");
        cartB.add("caderno"); cartB.remove("livro");
        Set<String> expected = new TreeSet<>(List.of("mochila", "caderno"));
        System.out.println("  início: " + start + " · A: +mochila −caneta · B: +caderno −livro · esperado: " + expected);
        Set<String> lww = cartB;                                   // B escreveu por último (pelo relógio)
        Set<String> union = new TreeSet<>(cartA);
        union.addAll(cartB);                                       // siblings do Dynamo, juntados por união
        OrSet oa = new OrSet();
        oa.add("A", "livro"); oa.add("A", "caneta");
        OrSet ob = oa.copy();
        oa.add("A", "mochila"); oa.remove("caneta");
        ob.add("B", "caderno"); ob.remove("livro");
        Set<String> orset = oa.merge(ob).elements();
        System.out.printf("  %-42s %-34s %s%n", "estratégia", "carrinho final", "o que deu errado");
        System.out.printf("  %-42s %-34s %s%n", "LWW do carrinho inteiro", lww, diff(lww, expected));
        System.out.printf("  %-42s %-34s %s%n", "siblings juntados por união (Dynamo, 2007)", union, diff(union, expected));
        System.out.printf("  %-42s %-34s %s%n", "OR-Set", orset, diff(orset, expected));
        System.out.println("  » O paper do Dynamo admite: com a união, itens apagados podem \"reaparecer\" no carrinho.");
        System.out.println("  » O OR-Set guarda as intenções de cada lado (quais adds cada remove viu) e junta certo.");
    }

    static String diff(Set<String> got, Set<String> expected) {
        Set<String> extra = new TreeSet<>(got), missing = new TreeSet<>(expected);
        extra.removeAll(expected);
        missing.removeAll(got);
        if (extra.isEmpty() && missing.isEmpty()) return "nada: certo";
        List<String> parts = new ArrayList<>();
        if (!missing.isEmpty()) parts.add("perdeu " + missing);
        if (!extra.isEmpty()) parts.add("ressuscitou " + extra);
        return String.join(", ", parts);
    }

    /** As três propriedades, testadas em estados aleatórios, e a convergência com ordem e duplicatas aleatórias. */
    static void scenario6_properties() {
        title("Cenário 6 — As propriedades do merge, testadas: 10.000 trios de estados aleatórios por tipo");
        Random rnd = new Random(6);
        System.out.printf("  %-26s %12s %12s %12s %22s%n", "tipo", "comutativo", "associativo", "idempotente", "convergiu (500 rodadas)");
        check("G-Counter", () -> randomG(rnd), rnd);
        check("PN-Counter", () -> randomPN(rnd), rnd);
        check("LWW-Register", () -> randomLww(rnd), rnd);
        check("MV-Register", () -> randomMv(rnd), rnd);
        check("2P-Set", () -> random2P(rnd), rnd);
        check("OR-Set", () -> randomOr(rnd), rnd);
        // contraexemplo: "somar" como merge
        int idem = 0, comm = 0, assoc = 0;
        for (int i = 0; i < 10_000; i++) {
            long a = rnd.nextInt(100), b = rnd.nextInt(100), c = rnd.nextInt(100);
            if (a + b == b + a) comm++;
            if ((a + b) + c == a + (b + c)) assoc++;
            if (a + a == a) idem++;
        }
        System.out.printf("  %-26s %12s %12s %12s %22s%n", "inteiro com merge = soma", pct(comm), pct(assoc), pct(idem), "—");
        System.out.println("  » Os seis tipos passam nas três propriedades em 100% dos casos e convergem com qualquer ordem e duplicatas.");
        System.out.println("  » Somar é comutativo e associativo, mas não idempotente: receber o mesmo estado duas vezes conta em dobro.");
    }

    static <T extends Crdt<T>> void check(String name, Supplier<T> gen, Random rnd) {
        int comm = 0, assoc = 0, idem = 0;
        for (int i = 0; i < 10_000; i++) {
            T a = gen.get(), b = gen.get(), c = gen.get();
            if (a.merge(b).equals(b.merge(a))) comm++;
            if (a.merge(b).merge(c).equals(a.merge(b.merge(c)))) assoc++;
            if (a.merge(a).equals(a)) idem++;
        }
        int converged = 0;
        for (int run = 0; run < 500; run++) {
            List<T> replicas = new ArrayList<>(List.of(gen.get(), gen.get(), gen.get(), gen.get()));
            List<T> received = new ArrayList<>(replicas);
            for (int k = 0; k < 6; k++) received.add(replicas.get(rnd.nextInt(4)));   // duplicatas
            List<T> finals = new ArrayList<>();
            for (int r = 0; r < 3; r++) {                    // 3 observadores, cada um recebe tudo em ordem aleatória
                java.util.Collections.shuffle(received, rnd);
                T acc = received.get(0).copy();
                for (T s : received) acc = acc.merge(s);
                finals.add(acc);
            }
            if (finals.get(0).equals(finals.get(1)) && finals.get(1).equals(finals.get(2))) converged++;
        }
        System.out.printf("  %-26s %12s %12s %12s %22s%n", name, pct(comm), pct(assoc), pct(idem), pct5(converged));
    }

    /** O custo: tombstones do OR-Set e o tamanho do estado do G-Counter, e o que o delta-state economiza. */
    static void scenario7_cost() {
        title("Cenário 7 — O preço: metadados que crescem e estado inteiro na rede");
        Random rnd = new Random(7);
        OrSet set = new OrSet();
        List<String> pool = new ArrayList<>();
        for (int i = 0; i < 100; i++) pool.add("item-" + i);
        System.out.printf("  %-22s %16s %10s %12s %16s %16s%n", "operações add/remove", "elementos vivos", "tags", "tombstones", "estado OR-Set", "conjunto simples");
        int ops = 0;
        for (int target : new int[]{100, 1_000, 10_000, 100_000}) {
            while (ops < target) {
                String e = pool.get(rnd.nextInt(pool.size()));
                if (rnd.nextBoolean()) set.add(R3.get(rnd.nextInt(3)), e); else set.remove(e);
                ops++;
            }
            int plain = set.elements().stream().mapToInt(String::length).sum();
            System.out.printf("  %-22s %16d %10s %12s %16s %16s%n", fmt(target), set.elements().size(), fmt(set.tagCount()), fmt(set.tombstones.size()), kb(set.sizeBytes()), kb(plain));
        }
        System.out.println("  » O conjunto tem ~50 itens, mas o OR-Set lembra de cada tag que já existiu. Na prática, tombstones são");
        System.out.println("    coletados quando todas as réplicas já os viram (exige saber quem viu o quê), ou o OR-Set usa version vectors.");
        System.out.println();
        int n = 100, rounds = 1_000, fullEvery = 10;
        Map<Integer, GCounter> reps = new TreeMap<>();
        Map<Integer, GCounter> lastShipped = new TreeMap<>();
        for (int i = 0; i < n; i++) { reps.put(i, new GCounter()); lastShipped.put(i, new GCounter()); }
        long fullBytes = 0, deltaBytes = 0, syncs = 0;
        for (int r = 0; r < rounds; r++) {
            for (int i = 0; i < n; i++) if (rnd.nextInt(10) == 0) reps.get(i).increment("r" + i, 1);
            for (int i = 0; i < n; i++) {
                int j = rnd.nextInt(n - 1);
                if (j >= i) j++;
                GCounter from = reps.get(i);
                fullBytes += from.sizeBytes();
                GCounter msg;
                if (r % fullEvery == 0) {
                    msg = from.copy();                       // de tempos em tempos, o estado inteiro (anti-entropy)
                } else {
                    msg = new GCounter();                    // delta: só as entradas que mudaram desde o último envio
                    GCounter prev = lastShipped.get(i);
                    from.counts.forEach((k, v) -> { if (!v.equals(prev.counts.get(k))) msg.counts.put(k, v); });
                }
                lastShipped.put(i, from.copy());
                deltaBytes += msg.sizeBytes();
                syncs++;
                reps.put(j, reps.get(j).merge(msg));         // o mesmo merge: um delta é um estado parcial
            }
        }
        for (int r = 0; r < 30; r++) for (int i = 0; i < n; i++) {    // rodadas finais de estado inteiro, sem escritas
            int j = rnd.nextInt(n);
            reps.put(j, reps.get(j).merge(reps.get(i)));
        }
        long distinct = reps.values().stream().distinct().count();
        System.out.printf("  G-Counter com %d réplicas, %s sincronizações (estado inteiro a cada %d rodadas, delta nas outras):%n", n, fmt(syncs), fullEvery);
        System.out.printf("    estado inteiro sempre: %s por mensagem, %s no total%n", kb(fullBytes / syncs), mb(fullBytes));
        System.out.printf("    delta-state:           %s por mensagem, %s no total (%.1fx menos) · no fim, %s%n", kb(deltaBytes / syncs), mb(deltaBytes),
                (double) fullBytes / deltaBytes, distinct == 1 ? "as 100 réplicas convergiram" : distinct + " estados diferentes");
        System.out.printf("  » Um número de 8 bytes vira um mapa de %s com 100 réplicas. O delta manda só o que mudou desde o último envio;%n", kb(fullBytes / syncs));
        System.out.println("    um delta é um pedaço de estado, então o merge é o mesmo. O estado inteiro, de vez em quando, cobre deltas perdidos.");
    }

    // ---------- geradores de estados aleatórios (para o cenário 6) ----------

    static GCounter randomG(Random rnd) {
        GCounter g = new GCounter();
        for (String r : R3) if (rnd.nextBoolean()) g.increment(r, rnd.nextInt(5));
        return g;
    }

    static PNCounter randomPN(Random rnd) {
        PNCounter p = new PNCounter();
        for (int i = 0; i < 4; i++) p.add(R3.get(rnd.nextInt(3)), rnd.nextInt(7) - 3);
        return p;
    }

    static LwwRegister randomLww(Random rnd) {
        // uma escrita é identificada por (timestamp, réplica): a mesma réplica não grava dois valores no mesmo instante
        LwwRegister l = new LwwRegister();
        long ts = rnd.nextInt(5);
        String r = R3.get(rnd.nextInt(3));
        l.set("v" + ts + r, ts, r);
        return l;
    }

    /** MV-Registers aleatórios a partir de uma história comum, para gerar versões concorrentes e dominadas. */
    static MvRegister randomMv(Random rnd) {
        MvRegister base = new MvRegister();
        base.set("v0", "A");
        MvRegister m = base.copy();
        for (int i = 0; i < rnd.nextInt(3); i++) m.set("v" + rnd.nextInt(4), R3.get(rnd.nextInt(3)));
        if (rnd.nextBoolean()) {
            MvRegister other = base.copy();
            other.set("w" + rnd.nextInt(4), R3.get(rnd.nextInt(3)));
            m = m.merge(other);
        }
        return m;
    }

    static TwoPSet random2P(Random rnd) {
        TwoPSet t = new TwoPSet();
        for (int i = 0; i < 4; i++) {
            String e = "e" + rnd.nextInt(4);
            if (rnd.nextInt(3) == 0) t.remove(e); else t.add(e);
        }
        return t;
    }

    static OrSet randomOr(Random rnd) {
        OrSet o = new OrSet();
        String r = R3.get(rnd.nextInt(3));
        for (int i = 0; i < 4; i++) {
            String e = "e" + rnd.nextInt(3);
            if (rnd.nextInt(3) == 0) o.remove(e); else o.add(r + rnd.nextInt(1000), e);
        }
        return o;
    }

    // ---------- formatação ----------

    static String pct(int ok) {
        return String.format("%.0f%%", ok / 100.0);
    }

    static String pct5(int ok) {
        return String.format("%d de 500", ok);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }

    static String kb(long bytes) {
        if (bytes >= 1024 * 1024) return String.format("%.1f MB", bytes / 1048576.0);
        return bytes >= 1024 ? String.format("%.1f KB", bytes / 1024.0) : bytes + " B";
    }

    static String mb(long bytes) {
        return String.format("%.1f MB", bytes / 1048576.0);
    }
}
