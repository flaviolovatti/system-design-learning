package systemdesign.partitioning.snapshot;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Demo de snapshot distribuído: por que gravar cada nó "no mesmo instante" erra o total, o algoritmo de
 * Chandy-Lamport com marcadores em canais FIFO, o que quebra sem FIFO e a variante de Lai-Yang, custo em
 * marcadores e duração, snapshots concorrentes, barreiras alinhadas × não alinhadas no estilo do Flink e
 * a volta a um checkpoint depois de uma queda. Acompanhe com docs/partitioning/86-distributed-snapshot.html.
 */
public class SnapshotDemo {

    static final long MS = 1000;
    static final int TRIALS = 200;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_naive();
        scenario2_chandyLamport();
        scenario3_noFifo();
        scenario4_cost();
        scenario5_concurrent();
        scenario6_barriers();
        scenario7_recovery();
    }

    // ------------------------------------------------------------------ roteiro curto (3 nós)
    /** O mesmo roteiro do simulador da página: A, B e C começam com 100 cada. */
    static List<Bank.Send> script() {
        return List.of(
                new Bank.Send(0, 0, 1, 30, 5 * MS),        // A → B 30, chega em 5 ms
                new Bank.Send(1 * MS, 1, 2, 20, 2 * MS),   // B → C 20, chega em 3 ms
                new Bank.Send(3500, 2, 0, 10, 4 * MS),     // C → A 10, chega em 7,5 ms
                new Bank.Send(6 * MS, 0, 2, 5, 2 * MS));   // A → C 5 depois de A gravar
    }

    static Bank.Options scripted(boolean fifo) {
        Bank.Options o = new Bank.Options();
        o.n = 3;
        o.initial = 100;
        o.fifo = fifo;
        o.script = script();
        o.markerDelayUs = 2 * MS;
        o.trace = true;
        return o;
    }

    static Bank.Options random(int n, long seed, boolean fifo) {
        Bank.Options o = new Bank.Options();
        o.n = n;
        o.seed = seed;
        o.fifo = fifo;
        return o;
    }

    static List<Bank.Init> naiveInits(int n, long at, double skewUs, long seed) {
        Rng r = new Rng(seed * 31 + 7);
        List<Bank.Init> l = new ArrayList<>();
        for (int j = 0; j < n; j++) {
            long sk = skewUs == 0 ? 0 : Math.round((r.nextDouble() * 2 - 1) * skewUs);
            l.add(new Bank.Init(at + sk, 0, j));
        }
        return l;
    }

    static String balances(Bank.Result r) {
        StringBuilder sb = new StringBuilder();
        for (int j = 0; j < r.balances().length; j++) sb.append(j == 0 ? "" : ", ").append(Bank.name(j)).append(" = ").append(r.balances()[j]);
        return sb.toString();
    }

    static String ms(double v) {
        return String.format("%.2f ms", v);
    }

    // ------------------------------------------------------------------ 1
    static void scenario1_naive() {
        title("Cenário 1: snapshot ingênuo, cada nó grava o saldo no mesmo instante do relógio");
        System.out.println("Roteiro curto: A, B e C com 100 cada (total 300). Todos gravam em t = 2 ms, relógios perfeitos.");
        Bank b = new Bank(scripted(true), Bank.Algo.NAIVE, naiveInits(3, 2 * MS, 0, 0));
        Bank.Result r = b.run().get(0);
        b.trace().forEach(l -> System.out.println("  " + l));
        System.out.printf("  gravado: %s → total %d (esperado %d, erro %d); %d transferência(s) em trânsito ficaram fora%n",
                balances(r), r.total(), r.expected(), r.error(), r.inTransit());
        System.out.println();
        System.out.println("Banco aleatório: 4 nós com 1000 cada (total 4000), transferências de 1 a 50 a cada ~1 ms por nó,");
        System.out.println("atraso de 1 ms + exponencial de média 2 ms. Snapshot em t = 50 ms; " + TRIALS + " execuções por linha.");
        System.out.println("desvio de relógio  totais errados  erro médio |x|  maior falta  maior sobra  órfãs/exec  em trânsito/exec");
        for (double skewMs : new double[] {0, 0.5, 2, 10}) {
            int wrong = 0, orphans = 0, transit = 0;
            long absErr = 0, minErr = 0, maxErr = 0;
            for (int t = 0; t < TRIALS; t++) {
                Bank.Result x = new Bank(random(4, 1000 + t, true), Bank.Algo.NAIVE, naiveInits(4, 50 * MS, skewMs * MS, 1000 + t)).run().get(0);
                if (x.error() != 0) wrong++;
                absErr += Math.abs(x.error());
                minErr = Math.min(minErr, x.error());
                maxErr = Math.max(maxErr, x.error());
                orphans += x.orphans();
                transit += x.inTransit();
            }
            System.out.printf("  ± %4.1f ms          %3d de %d      %7.1f       %6d       %+6d      %5.2f       %5.2f%n",
                    skewMs, wrong, TRIALS, (double) absErr / TRIALS, minErr, maxErr, (double) orphans / TRIALS, (double) transit / TRIALS);
        }
        System.out.println("Falta = dinheiro em trânsito que ninguém gravou. Sobra = mensagem órfã: recebida antes do corte do");
        System.out.println("destino e enviada depois do corte do remetente, contada nos dois saldos. Com relógio perfeito não há");
        System.out.println("órfãs, mas o dinheiro em trânsito continua fora.");
    }

    // ------------------------------------------------------------------ 2
    static void scenario2_chandyLamport() {
        title("Cenário 2: Chandy-Lamport, marcadores em canais FIFO");
        System.out.println("Mesmo roteiro; A inicia em t = 2 ms. Marcador leva 2 ms, mas num canal FIFO não ultrapassa a mensagem anterior.");
        Bank b = new Bank(scripted(true), Bank.Algo.CHANDY_LAMPORT, List.of(new Bank.Init(2 * MS, 0, 0)));
        Bank.Result r = b.run().get(0);
        b.trace().forEach(l -> System.out.println("  " + l));
        System.out.printf("  estado gravado: %s; canais: %d mensagem(ns), %d → total %d (esperado %d)%n",
                balances(r), r.recordedMsgs(), r.recordedMoney(), r.total(), r.expected());
        System.out.printf("  marcadores: %d (um por canal); snapshot completo em %.3f ms depois de iniciado; órfãs: %d%n",
                r.markers(), r.durationMs(), r.orphans());
        System.out.println();
        System.out.println("Banco aleatório, 4 nós, A inicia em t = 50 ms, " + TRIALS + " execuções:");
        int wrong = 0, orphans = 0, exact = 0, complete = 0, msgs = 0;
        long money = 0;
        double dur = 0, maxDur = 0;
        for (int t = 0; t < TRIALS; t++) {
            Bank.Result x = new Bank(random(4, 1000 + t, true), Bank.Algo.CHANDY_LAMPORT, List.of(new Bank.Init(50 * MS, 0, 0))).run().get(0);
            if (x.error() != 0) wrong++;
            orphans += x.orphans();
            if (x.channelsExact()) exact++;
            if (x.complete()) complete++;
            msgs += x.recordedMsgs();
            money += x.recordedMoney();
            dur += x.durationMs();
            maxDur = Math.max(maxDur, x.durationMs());
        }
        System.out.printf("  totais errados: %d; órfãs: %d; canais gravados = exatamente o que estava em trânsito no corte: %d de %d%n",
                wrong, orphans, exact, TRIALS);
        System.out.printf("  snapshots completos: %d; por snapshot: %.2f mensagens gravadas nos canais (%.1f de dinheiro); duração média %s, maior %s%n",
                complete, (double) msgs / TRIALS, (double) money / TRIALS, ms(dur / TRIALS), ms(maxDur));
        System.out.println("  sem gravar os canais (só os saldos do corte), faltariam em média " + String.format("%.1f", (double) money / TRIALS) + " por snapshot.");
    }

    // ------------------------------------------------------------------ 3
    static void scenario3_noFifo() {
        title("Cenário 3: sem FIFO o marcador ultrapassa a mensagem; Lai-Yang resolve com cores e contadores");
        System.out.println("Mesmo roteiro, canais sem FIFO: o marcador A → B (2 ms) chega antes da transferência de 30 (5 ms) e o");
        System.out.println("marcador C → A (2 ms) chega antes da transferência de 10 (4 ms).");
        Bank b = new Bank(scripted(false), Bank.Algo.CHANDY_LAMPORT, List.of(new Bank.Init(2 * MS, 0, 0)));
        Bank.Result r = b.run().get(0);
        b.trace().forEach(l -> System.out.println("  " + l));
        System.out.printf("  Chandy-Lamport sem FIFO: %s; canais %d → total %d (esperado %d, erro %d)%n",
                balances(r), r.recordedMoney(), r.total(), r.expected(), r.error());
        System.out.println();
        b = new Bank(scripted(false), Bank.Algo.LAI_YANG, List.of(new Bank.Init(2 * MS, 0, 0)));
        r = b.run().get(0);
        b.trace().forEach(l -> System.out.println("  " + l));
        System.out.printf("  Lai-Yang sem FIFO: %s; canais %d → total %d (esperado %d)%n", balances(r), r.recordedMoney(), r.total(), r.expected());
        System.out.println();
        System.out.println("Banco aleatório sem FIFO, 4 nós, " + TRIALS + " execuções:");
        System.out.println("algoritmo                totais errados  erro médio |x|  maior falta  maior sobra  órfãs  completos");
        for (Bank.Algo a : new Bank.Algo[] {Bank.Algo.CHANDY_LAMPORT, Bank.Algo.LAI_YANG}) {
            int wrong = 0, orphans = 0, complete = 0;
            long abs = 0, min = 0, max = 0;
            for (int t = 0; t < TRIALS; t++) {
                Bank.Result x = new Bank(random(4, 1000 + t, false), a, List.of(new Bank.Init(50 * MS, 0, 0))).run().get(0);
                if (x.error() != 0) wrong++;
                abs += Math.abs(x.error());
                min = Math.min(min, x.error());
                max = Math.max(max, x.error());
                orphans += x.orphans();
                if (x.complete()) complete++;
            }
            System.out.printf("  %-22s %3d de %d      %6.1f       %6d       %+5d     %4d    %d%n",
                    a == Bank.Algo.CHANDY_LAMPORT ? "Chandy-Lamport" : "Lai-Yang", wrong, TRIALS, (double) abs / TRIALS, min, max, orphans, complete);
        }
    }

    // ------------------------------------------------------------------ 4
    static void scenario4_cost() {
        title("Cenário 4: custo — marcadores, mensagens gravadas e duração");
        System.out.println("Chandy-Lamport, FIFO, snapshot em t = 50 ms, média de 50 execuções por linha.");
        System.out.println("topologia        nós  canais  marcadores  transf./100 ms  marcadores/transf.  msgs gravadas  duração média  maior");
        int[][] cfg = {{4, 0}, {8, 0}, {16, 0}, {32, 0}, {16, 1}};
        for (int[] c : cfg) costRow(c[0], c[1] == 1, 1000, "");
        costRow(8, false, 500, " (2× tráfego)");
        System.out.println("Marcadores = 1 por canal. No anel só há n canais, mas o último nó só grava depois de o marcador dar a volta.");
    }

    static void costRow(int n, boolean ring, double sendMean, String tag) {
        int runs = 50;
        long markers = 0, sent = 0, msgs = 0;
        double dur = 0, maxDur = 0;
        for (int t = 0; t < runs; t++) {
            Bank.Options o = random(n, 5000 + t, true);
            o.ring = ring;
            o.sendMeanUs = sendMean;
            Bank b = new Bank(o, Bank.Algo.CHANDY_LAMPORT, List.of(new Bank.Init(50 * MS, 0, 0)));
            Bank.Result x = b.run().get(0);
            if (x.error() != 0) throw new IllegalStateException("snapshot errado");
            markers += x.markers();
            sent += b.transfersSent();
            msgs += x.recordedMsgs();
            dur += x.durationMs();
            maxDur = Math.max(maxDur, x.durationMs());
        }
        int channels = ring ? n : n * (n - 1);
        System.out.printf("  %-14s %4d  %6d  %8d    %10.0f       %8.1f%%         %7.1f      %9s  %9s%n",
                (ring ? "anel" : "completo") + tag, n, channels, markers / runs, (double) sent / runs,
                100.0 * markers / sent, (double) msgs / runs, ms(dur / runs), ms(maxDur));
    }

    // ------------------------------------------------------------------ 5
    static void scenario5_concurrent() {
        title("Cenário 5: vários iniciadores e snapshots sobrepostos");
        System.out.println("8 nós com 1000 cada (total 8000), FIFO, mesma semente em todas as linhas.");
        report("A e E iniciam o MESMO snapshot em t = 50 ms", List.of(new Bank.Init(50 * MS, 0, 0), new Bank.Init(50 * MS, 0, 4)));
        report("snapshot 1 por A em 50 ms e snapshot 2 por D em 51 ms (sobrepostos)", List.of(new Bank.Init(50 * MS, 0, 0), new Bank.Init(51 * MS, 1, 3)));
        List<Bank.Init> periodic = new ArrayList<>();
        for (int k = 0; k < 9; k++) periodic.add(new Bank.Init((10 + 10L * k) * MS, k, k % 8));
        report("um snapshot a cada 10 ms, iniciador em rodízio (9 snapshots)", periodic);
    }

    static void report(String label, List<Bank.Init> inits) {
        Bank b = new Bank(random(8, 77, true), Bank.Algo.CHANDY_LAMPORT, inits);
        List<Bank.Result> rs = b.run();
        System.out.println("  " + label + ":");
        int ok = 0;
        double maxDur = 0;
        for (Bank.Result r : rs) {
            if (r.error() == 0 && r.orphans() == 0 && r.channelsExact() && r.complete()) ok++;
            maxDur = Math.max(maxDur, r.durationMs());
        }
        if (rs.size() <= 2) {
            for (Bank.Result r : rs) {
                System.out.printf("    snapshot %d: total %d, órfãs %d, canais exatos %s, marcadores %d, duração %s%n",
                        r.snap() + 1, r.total(), r.orphans(), r.channelsExact() ? "sim" : "não", r.markers(), ms(r.durationMs()));
            }
        }
        System.out.printf("    corretos: %d de %d; marcadores no total: %d para %d transferências (%.1f%%); maior duração %s%n",
                ok, rs.size(), b.markersSent(), b.transfersSent(), 100.0 * b.markersSent() / b.transfersSent(), ms(maxDur));
    }

    // ------------------------------------------------------------------ 6
    static Barriers.Options flink(int cap, int period2, boolean aligned) {
        return new Barriers.Options(cap, 25, period2, 10, aligned, 300 * MS, 20000, 40000, -1, Barriers.Recovery.NONE);
    }

    static void scenario6_barriers() {
        title("Cenário 6: barreiras no fluxo (estilo Flink) — alinhado × não alinhado");
        System.out.println("S1 a 40 mil/s e S2 a 100 mil/s para um operador J que processa 100 mil/s (10 µs por registro), lendo em rodízio.");
        System.out.println("S2 recebe só os 60 mil/s que sobram: o buffer de S2 enche e S2 fica freado (backpressure). Checkpoint em t = 300 ms.");
        System.out.println("carga           buffer  modo           duração do ckpt  em voo gravados  maior fila parada  latência S1 antes  durante");
        for (int cap : new int[] {500, 2000, 8000}) {
            for (boolean al : new boolean[] {true, false}) row("com backpressure", cap, 10, al);
        }
        for (boolean al : new boolean[] {true, false}) row("sem backpressure", 2000, 40, al);
        System.out.println("Alinhado: J para de ler S1 depois da barreira de S1 até drenar o buffer de S2 até a barreira dele.");
        System.out.println("Não alinhado: a barreira passa à frente; o que está nos buffers vai para o checkpoint (o estado do canal).");
    }

    static void row(String load, int cap, int period2, boolean aligned) {
        Barriers.Result r = Barriers.run(flink(cap, period2, aligned));
        System.out.printf("  %-16s %5d  %-13s  %12s     %8d         %8d           %9s     %9s%n",
                load, cap, aligned ? "alinhado" : "não alinhado", ms(r.durationMs()), r.inflightSaved(), r.maxWaitingBlocked(),
                ms(r.maxLatencyS1BeforeMs()), ms(r.maxLatencyS1DuringMs()));
    }

    // ------------------------------------------------------------------ 7
    static void scenario7_recovery() {
        title("Cenário 7: queda depois do checkpoint e volta a ele");
        System.out.println("Mesmo fluxo com backpressure, buffer 2000; S1 manda 20000 registros e S2 40000. Checkpoint em 300 ms,");
        System.out.println("queda em 400 ms (reinício instantâneo). J guarda a soma dos valores; esperado = soma de todos os registros uma vez.");
        System.out.println("modo           recuperação                                    soma final  esperado  diferença  registros reprocessados");
        Object[][] cases = {
                {true, Barriers.Recovery.RESTORE, "estado + offsets do checkpoint"},
                {false, Barriers.Recovery.RESTORE, "estado + offsets + registros em voo gravados"},
                {false, Barriers.Recovery.RESTORE_DROP_INFLIGHT, "estado + offsets, sem os registros em voo"},
                {true, Barriers.Recovery.RESTORE_REWIND_ZERO, "estado do checkpoint, fontes desde o offset 0"},
                {true, Barriers.Recovery.RESTART_FROM_SCRATCH, "sem checkpoint: estado zerado, fontes desde 0"},
        };
        for (Object[] c : cases) {
            boolean al = (Boolean) c[0];
            Barriers.Recovery rec = (Barriers.Recovery) c[1];
            Barriers.Result r = Barriers.run(new Barriers.Options(2000, 25, 10, 10, al, 300 * MS, 20000, 40000, 400 * MS, rec));
            System.out.printf("  %-13s  %-45s  %9d  %8d  %+9d  %8d%n",
                    al ? "alinhado" : "não alinhado", c[2], r.sum(), r.expected(), r.sum() - r.expected(), r.redone());
        }
        System.out.println("Voltar ao checkpoint dá o estado exato (exactly-once do estado) desde que fontes possam reler a partir do");
        System.out.println("offset gravado. Os efeitos externos já emitidos entre o checkpoint e a queda são outro problema (ver exemplo 14).");
    }
}
