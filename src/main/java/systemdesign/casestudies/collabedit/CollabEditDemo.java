package systemdesign.casestudies.collabedit;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.function.Function;

/**
 * Estudo de caso: edição colaborativa (estilo Google Docs) em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/52-collaborative-editing.html.
 */
public class CollabEditDemo {

    static final String INITIAL = "Ata da reunião: ";
    static final String LETTERS = "abcdefghijklmnopqrstuvwxyz ";

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_convergence();
        scenario2_locks();
        scenario3_intention();
        scenario4_offline();
        scenario5_metadata();
        scenario6_persistence();
        scenario7_scale();
    }

    /** Três editores, edições aleatórias concorrentes: as cópias terminam iguais? */
    static void scenario1_convergence() {
        title("Cenário 1 — Três editores ao mesmo tempo (1.000 sessões de 20 s, 300 edições cada, latências 50/100/150 ms)");
        int runs = 1_000;
        System.out.printf("  %-30s %18s %14s %20s%n", "", "sessões divergentes", "mensagens/sessão", "transformações/edição");
        List<Function<Net, Editor>> systems = List.of(
                net -> new Editor.Naive(net, INITIAL, 3, 100),
                net -> new Editor.Ot(net, INITIAL, 50, 100, 150),
                net -> new Editor.Crdt(net, INITIAL, 50, 100, 150));
        String[] example = new String[3];
        for (Function<Net, Editor> make : systems) {
            int divergent = 0;
            long messages = 0, transforms = 0, edits = 0;
            String name = null;
            for (int r = 0; r < runs; r++) {
                Net net = new Net(1_000 + r);
                Editor ed = make.apply(net);
                name = ed.name();
                edits += randomSession(ed, net, 100, 20_000, new Random(r));
                net.run();
                if (!ed.converged()) {
                    divergent++;
                    if (example[0] == null) for (int i = 0; i < 3; i++) example[i] = ed.text(i);
                }
                messages += net.messages;
                if (ed instanceof Editor.Ot ot) transforms += ot.sys.transforms;
            }
            System.out.printf("  %-30s %13s de %,d %14s %20s%n", name, fmt(divergent), runs, fmt(messages / runs),
                    ed(transforms, edits));
        }
        System.out.println("  uma sessão divergente do ingênuo, começo de cada cópia:");
        for (int i = 0; i < 3; i++) System.out.printf("    editor %d: \"%s…\"%n", i, example[i].substring(0, Math.min(46, example[i].length())));
        System.out.println("  » Com posições cruas, \"inserir na posição 12\" aponta para lugares diferentes em cada cópia assim que outro editou antes.");
        System.out.println("  » OT (com servidor que ordena) e o CRDT (sem servidor) convergem em todas as sessões.");
    }

    /** Um lock por documento ou por parágrafo: nada diverge, mas quem digita espera. */
    static void scenario2_locks() {
        title("Cenário 2 — Lock: só um escreve por vez (latência 100 ms, 10 minutos de digitação)");
        System.out.printf("  %-34s %10s %16s %14s %14s%n", "", "rajadas", "esperaram fila", "espera média", "espera p95");
        for (int editors : new int[]{3, 10}) {
            for (int locks : new int[]{1, 10}) {
                LockSim.Result r = LockSim.run(editors, locks, 100, 600_000, 7);
                System.out.printf("  %-34s %10s %15.1f%% %11.0f ms %11.0f ms%n",
                        editors + " editores, lock " + (locks == 1 ? "do documento" : "por parágrafo (10)"),
                        fmt(r.bursts()), 100.0 * r.waited() / r.bursts(), r.meanWaitMs(), r.p95WaitMs());
            }
        }
        System.out.printf("  %-34s %10s %16s %14s %14s%n", "OT ou CRDT", "—", "—", "0 ms", "0 ms");
        System.out.println("  » Mesmo sem disputa, cada rajada começa uma ida e volta (200 ms) depois da primeira tecla.");
        System.out.println("  » Com 10 pessoas num documento, o lock único vira fila: segundos de espera para começar a digitar.");
        System.out.println("  » OT e CRDT aplicam a tecla na hora, localmente, e resolvem a concorrência depois.");
    }

    /** Duas pessoas digitam palavras no mesmo ponto ao mesmo tempo. */
    static void scenario3_intention() {
        title("Cenário 3 — Intenção: Ana digita \"mundo\" e Bia digita \"pessoal\" no mesmo ponto de \"Olá !\" (200 ms de latência)");
        String base = "Olá !";
        int at = 4;
        // ingênuo
        {
            Net net = new Net(3);
            NaiveSystem sys = new NaiveSystem(net, base, 2, 200);
            int[] cursor = {at, at};
            typeWords(net, (site, ch) -> {
                Op op = Op.ins(cursor[site], ch, site);
                cursor[site]++;
                sys.local(site, op);
            });
            net.run();
            System.out.printf("  %-24s Ana vê \"%s\" · Bia vê \"%s\"%n", "ingênuo", sys.doc(0), sys.doc(1));
        }
        // OT
        {
            Net net = new Net(3);
            OtSystem sys = new OtSystem(net, base, 200, 200);
            sys.clients.forEach(c -> c.cursor = at);
            typeWords(net, (site, ch) -> {
                OtSystem.Client c = sys.clients.get(site);
                c.local(Op.ins(c.cursor, ch, site));
                c.cursor++;
            });
            net.run();
            System.out.printf("  %-24s Ana vê \"%s\" · Bia vê \"%s\"%n", "OT com servidor", sys.clients.get(0).doc, sys.clients.get(1).doc);
        }
        // CRDT
        {
            Net net = new Net(3);
            Editor.Crdt sys = new Editor.Crdt(net, base, 200, 200);
            Rga.Id[] last = {sys.replicas.get(0).idAtVisible(at - 1), sys.replicas.get(1).idAtVisible(at - 1)};
            typeWords(net, (site, ch) -> {
                Rga.Ins op = sys.replicas.get(site).insertAfter(last[site], ch);
                last[site] = op.id();
                sys.broadcast(site, op);
            });
            net.run();
            System.out.printf("  %-24s Ana vê \"%s\" · Bia vê \"%s\"%n", "CRDT RGA", sys.text(0), sys.text(1));
        }
        System.out.println("  » O ingênuo embaralha e diverge. OT e RGA convergem e mantêm cada palavra inteira:");
        System.out.println("    cada um digita grudado no próprio último caractere, e a regra de desempate decide qual palavra vem antes.");
        System.out.println("  » Convergir não basta: \"mpuensdsoo\" também seria igual nas duas telas. A intenção (palavras inteiras) é outro requisito.");
    }

    /** Um editor fica 10 minutos offline digitando e depois volta. */
    static void scenario4_offline() {
        title("Cenário 4 — Offline: o editor 2 perde a conexão por 10 minutos e continua digitando");
        System.out.printf("  %-26s %12s %26s %20s%n", "", "convergiu", "tempo para sincronizar", "maior fila local");
        for (int kind = 0; kind < 2; kind++) {
            Net net = new Net(42);
            Editor ed = kind == 0 ? new Editor.Ot(net, INITIAL, 100, 100, 100) : new Editor.Crdt(net, INITIAL, 100, 100, 100);
            net.offline(2, 5_000, 605_000);
            Random rnd = new Random(5);
            for (int i = 0; i < 300; i++) {                       // todos digitam durante a queda
                for (int s = 0; s < 3; s++) {
                    int site = s;
                    net.at(5_000 + i * 2_000 + rnd.nextInt(1_000), () -> randomEdit(ed, site, rnd));
                }
            }
            double[] syncedAt = {-1};
            for (double t = 605_000; t < 1_000_000; t += 100) {
                double tt = t;
                net.at(t, () -> { if (syncedAt[0] < 0 && ed.converged() && quiet(ed)) syncedAt[0] = tt; });
            }
            net.run();
            int maxQueue = ed instanceof Editor.Ot ot ? ot.sys.clients.get(2).maxQueue : ((Editor.Crdt) ed).replicas.stream().mapToInt(r -> r.maxBuffered).max().orElse(0);
            System.out.printf("  %-26s %12s %23.1f s %20s%n", ed.name(), ed.converged() ? "sim" : "NÃO",
                    (syncedAt[0] - 605_000) / 1000, fmt(maxQueue) + (kind == 0 ? " ops na fila" : " ops no buffer"));
        }
        System.out.println("  » O CRDT troca as operações acumuladas de uma vez: cada lado integra as do outro, em qualquer ordem.");
        System.out.println("  » Este OT manda uma operação por ida e volta: 300 edições represadas levam ~300 × 200 ms.");
        System.out.println("    Implementações reais compõem a fila numa operação só antes de mandar, e o reencontro fica rápido também.");
    }

    /** Quanto o CRDT guarda além do texto. */
    static void scenario5_metadata() {
        title("Cenário 5 — O preço do CRDT: ids e tombstones (uma sessão de escrita com muita reescrita)");
        Rga r = new Rga(0);
        Random rnd = new Random(9);
        int typed = 0, deleted = 0;
        for (int i = 0; i < 60_000; i++) {
            int len = r.visibleLength();
            if (len > 0 && rnd.nextInt(100) < 40) { r.localDelete(rnd.nextInt(len)); deleted++; }
            else { r.localInsert(rnd.nextInt(len + 1), LETTERS.charAt(rnd.nextInt(LETTERS.length()))); typed++; }
        }
        long live = r.visibleLength(), total = r.list.size(), tomb = r.tombstones();
        System.out.printf("  %s caracteres digitados, %s apagados → texto final com %s caracteres%n", fmt(typed), fmt(deleted), fmt(live));
        System.out.printf("  a réplica guarda %s elementos: %s vivos + %s tombstones (%.0f%%)%n", fmt(total), fmt(live), fmt(tomb), 100.0 * tomb / total);
        System.out.printf("  memória: texto puro %s KB (2 B/caractere) × RGA %s KB (%d B/elemento) = %.1f×%n",
                kb(live * 2), kb(total * Rga.BYTES_PER_ELEM), Rga.BYTES_PER_ELEM, (double) total * Rga.BYTES_PER_ELEM / (live * 2));
        System.out.println("  » Um tombstone só pode sumir quando todas as réplicas já viram o delete e ninguém mais vai inserir \"depois dele\".");
        System.out.println("  » Yjs e Automerge comprimem muito isso: ids consecutivos do mesmo autor viram um intervalo (run-length).");
    }

    /** Guardar o documento: log de operações e snapshots. */
    static void scenario6_persistence() {
        title("Cenário 6 — Persistência: log de operações + snapshot (documento com 200 mil edições)");
        Random rnd = new Random(11);
        List<Op> log = new ArrayList<>();
        StringBuilder doc = new StringBuilder();
        for (int i = 0; i < 200_000; i++) {
            Op op = doc.length() > 0 && rnd.nextInt(100) < 35 ? Op.del(rnd.nextInt(doc.length()), 0)
                    : Op.ins(rnd.nextInt(doc.length() + 1), LETTERS.charAt(rnd.nextInt(LETTERS.length())), 0);
            op.applyTo(doc);
            log.add(op);
        }
        System.out.printf("  documento final: %s caracteres · log: %s operações%n", fmt(doc.length()), fmt(log.size()));
        for (int every : new int[]{0, 10_000, 1_000}) {
            int replay = every == 0 ? log.size() : log.size() % every == 0 ? every : log.size() % every;
            long t0 = System.nanoTime();
            StringBuilder rebuilt = new StringBuilder();
            for (Op op : log) op.applyTo(rebuilt);
            double fullMs = (System.nanoTime() - t0) / 1e6;
            System.out.printf("  %-30s abrir o documento reaplica %7s operações%s%n",
                    every == 0 ? "só o log" : "snapshot a cada " + fmt(every), fmt(replay),
                    every == 0 ? String.format(" (%.0f ms nesta máquina; o texto confere: %s)", fullMs, rebuilt.toString().contentEquals(doc) ? "sim" : "não") : "");
        }
        System.out.println("  » O log é o histórico: \"ver como estava às 14h\" é reaplicar até a revisão daquela hora (como no exemplo 16).");
        System.out.println("  » O snapshot é só um atalho: pode ser apagado e refeito do log. Versões nomeadas são snapshots guardados.");
    }

    /** Estimativas: um documento mora num servidor só. */
    static void scenario7_scale() {
        title("Cenário 7 — Escala (estimativas): cada documento precisa de um único ponto que ordena");
        long docsActive = 200_000, editorsPerDoc = 2;
        double opsPerEditor = 2.0;
        double in = docsActive * editorsPerDoc * opsPerEditor;
        double out = docsActive * editorsPerDoc * opsPerEditor * (editorsPerDoc - 1 + 1);   // eco para os outros + ack
        System.out.printf("  %s documentos abertos ao mesmo tempo · %d editores cada · %.0f edições/s por editor (agrupando teclas)%n", fmt(docsActive), editorsPerDoc, opsPerEditor);
        System.out.printf("  → %s operações/s entrando e %s mensagens/s saindo, espalhadas pelos servidores%n", fmt((long) in), fmt((long) out));
        int big = 200;
        System.out.printf("  um documento numa aula com %d editores: %s ops/s entram NUM servidor e %s mensagens/s saem dele%n",
                big, fmt((long) (big * opsPerEditor)), fmt((long) (big * opsPerEditor * big)));
        System.out.println("  » O OT precisa de uma ordem por documento: todos os editores de um documento vão ao mesmo servidor");
        System.out.println("    (roteamento por id do documento, como o consistent hashing do exemplo 04 e o sharding do 29).");
        System.out.println("  » O gargalo de um documento gigante é o fan-out para os leitores, não a ordenação; a saída é agrupar e limitar quem edita.");
    }

    // ---------- helpers ----------

    /** Cada editor faz {@code editsEach} edições aleatórias em instantes aleatórios. Devolve o total de edições. */
    static int randomSession(Editor ed, Net net, int editsEach, double durationMs, Random rnd) {
        int total = 0;
        for (int s = 0; s < ed.sites(); s++) {
            for (int i = 0; i < editsEach; i++) {
                int site = s;
                net.at(rnd.nextDouble() * durationMs, () -> randomEdit(ed, site, rnd));
                total++;
            }
        }
        return total;
    }

    static void randomEdit(Editor ed, int site, Random rnd) {
        int len = ed.length(site);
        if (len > 0 && rnd.nextInt(100) < 25) ed.delete(site, rnd.nextInt(len));
        else ed.insert(site, rnd.nextInt(len + 1), LETTERS.charAt(rnd.nextInt(LETTERS.length())));
    }

    interface Typer {
        void type(int site, char ch);
    }

    /** Ana digita "mundo" e Bia "pessoal", uma tecla a cada 200 ms, começando juntas. */
    static void typeWords(Net net, Typer typer) {
        String[] words = {"mundo", "pessoal"};
        for (int s = 0; s < 2; s++) {
            for (int i = 0; i < words[s].length(); i++) {
                int site = s;
                char ch = words[s].charAt(i);
                net.at(i * 200.0 + s * 7, () -> typer.type(site, ch));
            }
        }
    }

    static boolean quiet(Editor ed) {
        if (ed instanceof Editor.Ot ot) return ot.sys.clients.stream().allMatch(OtSystem.Client::idle);
        return true;
    }

    static String ed(long transforms, long edits) {
        return transforms == 0 ? "—" : String.format("%.1f", (double) transforms / edits);
    }

    static String kb(long bytes) {
        return String.format("%,.0f", bytes / 1024.0);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
