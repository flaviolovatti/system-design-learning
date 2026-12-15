package systemdesign.partitioning.distlock;

import static systemdesign.common.Console.title;

import systemdesign.partitioning.distlock.LockService.Lease;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Demo de lock distribuído em 6 cenários.
 * Acompanhe a saída junto com docs/partitioning/12-distributed-lock.html.
 */
public class DistributedLockDemo {

    private static final Consumer<String> PRINT = s -> System.out.println("    " + s);

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_basics();
        scenario2_processPause();
        scenario3_wrongRelease();
        scenario4_renewal();
        scenario5_lostUpdates();
        scenario6_clockDrift();
    }

    /** Exclusão mútua e liberação automática quando o dono cai. */
    static void scenario1_basics() {
        title("Cenário 1 — O básico: exclusão mútua e lease (TTL de 10 s)");
        long[] now = {0};
        LockService svc = new LockService(() -> now[0], true, PRINT);
        Lease a = svc.tryAcquire("relatório", "A", 10_000).orElseThrow();
        svc.tryAcquire("relatório", "B", 10_000);
        now[0] = 2_000;
        svc.release(a);
        now[0] = 2_100;
        Lease b = svc.tryAcquire("relatório", "B", 10_000).orElseThrow();
        System.out.println("    … B cai sem liberar (kill -9, máquina desligada) …");
        now[0] = 5_000;
        svc.tryAcquire("relatório", "C", 10_000);
        now[0] = 12_100;
        svc.tryAcquire("relatório", "C", 10_000);
        System.out.println("  » Sem o TTL, a queda de B prenderia o relatório para sempre. Com TTL, o preço é esperar o prazo.");
        System.out.println("    Repare nos tokens: 33, 34, 35. Cada aquisição recebe um número maior que todos os anteriores.");
    }

    /** A pausa de processo: o dono antigo acorda e escreve achando que ainda tem o lock. */
    static void scenario2_processPause() {
        title("Cenário 2 — Pausa de processo (GC): dois donos ao mesmo tempo");
        for (FencedStorage.Fencing f : List.of(FencedStorage.Fencing.NONE, FencedStorage.Fencing.WRITES)) {
            System.out.printf("%n  %s%n", f == FencedStorage.Fencing.NONE ? "SEM fencing token" : "COM fencing token (o armazenamento confere)");
            long[] now = {0};
            LockService svc = new LockService(() -> now[0], true, PRINT);
            FencedStorage store = new FencedStorage(f);
            Lease a = svc.tryAcquire("arquivo", "A", 10_000).orElseThrow();
            now[0] = 9_900;
            System.out.println("    t= 9.900  A confere: \"meu lease vale até t=10.000, dá tempo\" … e entra numa pausa de GC de 15 s");
            now[0] = 10_500;
            Lease b = svc.tryAcquire("arquivo", "B", 10_000).orElseThrow();
            write(store, "B", "versão de B", b, now[0]);
            now[0] = 24_900;
            System.out.println("    t=24.900  A acorda da pausa, sem saber que o tempo passou, e grava");
            write(store, "A", "versão de A", a, now[0]);
            System.out.printf("    conteúdo final: \"%s\"%n", store.get("arquivo") == 1 ? "versão de B" : "versão de A (a de B foi PERDIDA)");
        }
        System.out.print("""
                » Conferir o lease antes de gravar não resolve: a pausa pode acontecer entre a conferência e a escrita.
                  Nenhum código no cliente consegue garantir que ele não vai pausar no meio.
                » Com fencing, quem decide é o armazenamento: o token 33 chegou depois do 34, então foi recusado.
                """.indent(2));
    }

    private static void write(FencedStorage store, String who, String content, Lease l, long t) {
        try {
            store.write("arquivo", content.contains("B") ? 1 : 2, l.token());
            System.out.printf("    t=%,6d  %s grava \"%s\" com token %d → ACEITO%n", t, who, content, l.token());
        } catch (FencedStorage.StaleTokenException e) {
            System.out.printf("    t=%,6d  %s grava \"%s\" com token %d → RECUSADO (%s)%n", t, who, content, l.token(), e.getMessage());
        }
    }

    /** DEL cego libera o lock de outro cliente. */
    static void scenario3_wrongRelease() {
        title("Cenário 3 — Liberar o lock dos outros (DEL cego × compare-and-delete)");
        for (boolean safe : new boolean[]{false, true}) {
            System.out.printf("%n  %s%n", safe ? "COMPARE-AND-DELETE (só libera se o token for o meu)" : "DEL CEGO (libera o que estiver lá)");
            long[] now = {0};
            LockService svc = new LockService(() -> now[0], safe, PRINT);
            Lease a = svc.tryAcquire("pedido:42", "A", 5_000).orElseThrow();
            System.out.println("    … A demora mais que o TTL (consulta lenta) …");
            now[0] = 6_000;
            svc.tryAcquire("pedido:42", "B", 5_000);
            now[0] = 7_000;
            System.out.println("    t= 7.000  A termina e libera \"o seu\" lock");
            svc.release(a);
            now[0] = 7_100;
            Optional<Lease> c = svc.tryAcquire("pedido:42", "C", 5_000);
            if (c.isPresent()) System.out.println("    » B e C trabalham no pedido:42 ao mesmo tempo.");
        }
        System.out.print("""

                » No Redis, o release seguro é um script Lua: GET, compara com o token do cliente e só então DEL,
                  tudo atômico. Um GET seguido de DEL separados tem a mesma corrida.
                """.indent(2));
    }

    /** Um job longo renova o lease; se o processo congela, a renovação falha e o job precisa parar. */
    static void scenario4_renewal() {
        title("Cenário 4 — Renovação do lease (job de 30 s, lease de 10 s, renova a cada 3 s)");
        long[] now = {0};
        LockService svc = new LockService(() -> now[0], true, PRINT);
        Lease l = svc.tryAcquire("migração", "worker-1", 10_000).orElseThrow();
        for (long t = 3_000; t <= 30_000; t += 3_000) {
            if (t == 12_000) {
                System.out.println("    … worker-1 congela por 11 s (sem renovar) …");
                now[0] = 23_000;
                svc.tryAcquire("migração", "worker-2", 10_000);
                Optional<Lease> r = svc.renew(l, 10_000);
                if (r.isEmpty()) {
                    System.out.println("    t=23.000  worker-1 percebe que perdeu o lock e ABORTA o job (não grava o resultado)");
                    break;
                }
                continue;
            }
            now[0] = t;
            Optional<Lease> r = svc.renew(l, 10_000);
            System.out.printf("    t=%,6d  worker-1 renova → lease até t=%,d%n", t, r.orElseThrow().expiresAt());
            l = r.get();
        }
        System.out.print("""
                » Renovar mantém o lock num job longo sem precisar de um TTL enorme (que demoraria a liberar
                  numa queda). É o "watchdog" do Redisson e o KeepAlive dos leases do etcd.
                » Mas a renovação não ajuda se o processo inteiro para: nem o job nem o renovador rodam.
                  Quando o worker volta, a primeira renovação falha, e ele precisa saber parar.
                  Se ele gravar algo antes de tentar renovar, de novo só o fencing salva.
                """.indent(2));
    }

    /** Monte Carlo: atualizações perdidas num contador com 5 clientes e pausas ocasionais. */
    static void scenario5_lostUpdates() {
        title("Cenário 5 — 5 clientes incrementando um contador (20 execuções de 2 min, lease de 1 s, pausas de GC em 3%)");
        System.out.printf("  %-38s | %-16s | %-13s | %-10s | %s%n", "proteção", "escritas aceitas", "valor final", "perdidas", "recusadas pelo token");
        for (CounterSimulation.Mode m : CounterSimulation.Mode.values()) {
            long accepted = 0, fin = 0, rejected = 0;
            for (int seed = 0; seed < 20; seed++) {
                CounterSimulation.Result r = CounterSimulation.run(m, 1000 + seed);
                accepted += r.acceptedWrites();
                fin += r.finalValue();
                rejected += r.rejected();
            }
            String name = switch (m) {
                case NO_LOCK -> "sem lock";
                case LOCK -> "lock com lease, sem fencing";
                case LOCK_FENCED_WRITES -> "lock + fencing nas escritas";
                case LOCK_FENCED_READ_WRITE -> "lock + fencing nas leituras e escritas";
            };
            System.out.printf("  %-38s | %,16d | %,13d | %,10d | %,d%n", name, accepted, fin, accepted - fin, rejected);
        }
        System.out.print("""
                » Sem lock: os clientes leem o mesmo valor e sobrescrevem uns aos outros o tempo todo.
                » Com lock e sem fencing: as perdas caem de 78% para 15%, mas continuam. Cada pausa maior que o
                  lease deixa dois donos ao mesmo tempo. Com pausas mais raras que as desta simulação, isso vira o
                  bug que aparece uma vez por semana em produção e ninguém consegue reproduzir.
                » Fencing só nas escritas reduz muito, mas não zera: se o dono antigo acorda na janela em que o
                  novo dono já LEU e ainda não escreveu, o armazenamento ainda não viu o token novo e aceita a
                  escrita atrasada. É raro (algumas dezenas em ~48 mil), mas existe. Com o token checado também
                  na leitura, nenhuma atualização se perde.
                """.indent(2));
    }

    /** Relógios: o cliente mede o lease com o relógio dele, o serviço com o seu. */
    static void scenario6_clockDrift() {
        title("Cenário 6 — Relógios: o lease medido em dois relógios diferentes");
        long ttl = 10_000;
        System.out.printf("  %-30s | %-26s | %-28s | %s%n", "relógio do cliente", "o cliente acha que vale até", "o serviço expira em", "dois donos por");
        for (double drift : new double[]{0.0, 0.05, 0.20}) {
            double clientBelieves = ttl / (1 - drift);         // relógio lento: 10 s locais levam mais tempo real
            double overlap = Math.max(0, clientBelieves - ttl);
            System.out.printf("  %-30s | %21.1f s   | %23.1f s   | %.1f s%n",
                    drift == 0 ? "exato" : String.format("%.0f%% mais lento", drift * 100), clientBelieves / 1000, ttl / 1000.0, overlap / 1000);
        }
        System.out.print("""
                » Por isso o cliente deve considerar o lease vencido ANTES: validade = TTL − tempo da aquisição − margem
                  para diferença de relógio (o Redlock faz essa conta). Ajuda, mas pausas e relógios que pulam ainda
                  escapam dela. A garantia continua vindo do fencing token, que não depende de relógio nenhum.
                """.indent(2));
    }
}
