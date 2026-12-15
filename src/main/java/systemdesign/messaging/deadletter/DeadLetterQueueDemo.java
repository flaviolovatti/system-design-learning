package systemdesign.messaging.deadletter;

import static systemdesign.common.Console.title;

import systemdesign.messaging.deadletter.WorkerPool.OnFailure;
import systemdesign.messaging.deadletter.WorkerPool.Outcome;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Demo de fila com dead-letter queue em 6 cenários.
 * Acompanhe a saída junto com docs/messaging/13-dead-letter-queue.html.
 */
public class DeadLetterQueueDemo {

    private static final Consumer<String> PRINT = s -> System.out.println("    " + s);
    private static final Consumer<String> SILENT = s -> {};

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_lifecycle();
        scenario2_poisonMessages();
        scenario3_fifoHeadOfLine();
        scenario4_shortVisibility();
        scenario5_transientOutage();
        scenario6_classifyAndRedrive();
    }

    /** Uma mensagem: recebida, invisível, consumidor cai, reaparece, é processada. */
    static void scenario1_lifecycle() {
        title("Cenário 1 — Ciclo de vida de uma mensagem (visibility timeout de 30 s)");
        long[] now = {0};
        MessageQueue q = new MessageQueue("pedidos", false, 0, null, () -> now[0], PRINT);
        String id = q.send("pedido #1001: R$ 250");
        System.out.println("    t=      0  send → " + q.describe(id));
        var a = q.receive(1, 30_000).getFirst();
        System.out.printf("    t=      0  worker-A recebe (handle %s) → %s%n", a.receiptHandle(), q.describe(id));
        now[0] = 1_000;
        System.out.printf("    t=  1.000  worker-B pede mensagens → %d (ela está invisível para os outros)%n", q.receive(1, 30_000).size());
        System.out.println("    t=  5.000  worker-A CAI no meio do processamento (não apaga)");
        now[0] = 30_000;
        System.out.println("    t= 30.000  o prazo venceu → " + q.describe(id));
        var b = q.receive(1, 30_000).getFirst();
        System.out.printf("    t= 30.000  worker-B recebe (handle %s, receiveCount %d)%n", b.receiptHandle(), b.receiveCount());
        now[0] = 31_000;
        System.out.printf("    t= 31.000  worker-A volta e tenta apagar com o handle antigo %s → %s%n", a.receiptHandle(), q.delete(a.receiptHandle()) ? "apagou" : "recusado");
        System.out.printf("    t= 31.500  worker-B termina e apaga com %s → %s · fila: %d mensagens%n", b.receiptHandle(), q.delete(b.receiptHandle()) ? "apagou" : "recusado", q.size());
        System.out.println("  » Nenhuma mensagem se perde quando um consumidor cai. O preço: ela pode ser processada mais de uma vez.");
    }

    /** 15% das mensagens nunca dão certo. Sem DLQ, elas tomam os workers. */
    static void scenario2_poisonMessages() {
        title("Cenário 2 — Mensagens venenosas: 1.000 pedidos, 150 corrompidos (4 workers, 10 min)");
        System.out.printf("  %-24s | %-22s | %-24s | %-18s | %s%n", "configuração", "pedidos bons feitos", "tentativas em venenosas", "último pedido bom", "na DLQ");
        for (int maxReceive : new int[]{0, 3}) {
            WorkerPool pool = new WorkerPool(1);
            MessageQueue dlq = new MessageQueue("dlq", false, 0, null, () -> pool.now, SILENT);
            MessageQueue q = new MessageQueue("pedidos", false, maxReceive, dlq, () -> pool.now, SILENT);
            for (int i = 0; i < 1000; i++) q.send(i % 20 < 3 ? "pedido-" + i + "-corrompido" : "pedido-" + i);
            pool.start(4, q, dlq, (m, n, t) -> m.body().endsWith("corrompido") ? Outcome.PERMANENT : Outcome.OK,
                    200, 5_000, OnFailure.WAIT_VISIBILITY, 0);
            pool.runUntil(600_000);
            System.out.printf("  %-24s | %,10d de 850     | %,24d | %18s | %d%n", maxReceive == 0 ? "sem DLQ" : "DLQ (maxReceiveCount 3)",
                    pool.succeeded, pool.failedAttempts, pool.succeeded == 850 ? String.format("t=%,.0f s", pool.lastSuccessAt / 1000.0) : "não terminou", dlq.size());
        }
        System.out.print("""
                » Sem DLQ, cada pedido corrompido volta a cada 5 s, para sempre. 150 deles × 1 tentativa a cada 5 s
                  ocupam os 4 workers quase o tempo todo, e os pedidos bons ficam esperando na fila.
                » Com DLQ, cada corrompido custa 3 tentativas e sai do caminho. Os pedidos bons terminam em
                  cerca de 1 minuto, e os 150 ficam guardados para alguém investigar.
                """.indent(2));
    }

    /** FIFO: uma mensagem venenosa bloqueia o grupo inteiro. */
    static void scenario3_fifoHeadOfLine() {
        title("Cenário 3 — Fila FIFO: a mensagem 3 do cliente-7 é venenosa (10 clientes × 20 mensagens)");
        for (int maxReceive : new int[]{0, 3}) {
            WorkerPool pool = new WorkerPool(2);
            List<String> moved = new ArrayList<>();
            MessageQueue dlq = new MessageQueue("dlq.fifo", true, 0, null, () -> pool.now, SILENT);
            MessageQueue q = new MessageQueue("eventos.fifo", true, maxReceive, dlq, () -> pool.now, moved::add);
            for (int i = 1; i <= 20; i++) for (int c = 0; c < 10; c++) q.send("cliente-" + c + "#" + i, "cliente-" + c);
            pool.start(3, q, dlq, (m, n, t) -> m.body().equals("cliente-7#3") ? Outcome.PERMANENT : Outcome.OK,
                    100, 5_000, OnFailure.WAIT_VISIBILITY, 0);
            pool.runUntil(300_000);
            int c6 = count(pool, "cliente-6#"), c7 = count(pool, "cliente-7#");
            System.out.printf("  %-24s cliente-6: %2d/20 processadas · cliente-7: %2d/20 processadas · fila: %d · DLQ: %s%n",
                    maxReceive == 0 ? "SEM DLQ:" : "COM DLQ (maxReceive 3):", c6, c7, q.size(), dlq.bodies());
            moved.forEach(l -> System.out.println("      " + l));
        }
        System.out.print("""
                » Numa FIFO, a ordem dentro do grupo é garantida: a mensagem 4 do cliente-7 só sai depois da 3.
                  Se a 3 nunca dá certo, as outras 17 do cliente-7 esperam para sempre. Os outros clientes seguem.
                » Com DLQ, a 3 sai depois de 3 tentativas e o grupo anda. Mas atenção: o cliente-7 processou a 4
                  sem a 3. Se a ordem importa de verdade (ex.: "criar conta" antes de "depositar"), o consumidor
                  precisa tratar a lacuna, ou o grupo deve ficar parado até alguém resolver.
                """.indent(2));
    }

    private static int count(WorkerPool pool, String prefix) {
        return (int) pool.successesPerBody.keySet().stream().filter(b -> b.startsWith(prefix)).count();
    }

    /** Processamento mais longo que o visibility timeout: a mensagem é entregue de novo durante o trabalho. */
    static void scenario4_shortVisibility() {
        title("Cenário 4 — Visibility timeout menor que o processamento (200 mensagens, ~30 s cada)");
        System.out.printf("  %-26s | %-24s | %s%n", "visibility timeout", "processamentos completos", "duplicados");
        for (long vis : new long[]{20_000, 45_000, 90_000}) {
            WorkerPool pool = new WorkerPool(3);
            MessageQueue q = new MessageQueue("faturas", false, 0, null, () -> pool.now, SILENT);
            for (int i = 0; i < 200; i++) q.send("fatura-" + i);
            pool.start(20, q, null, (m, n, t) -> Outcome.OK, 30_000, vis, OnFailure.WAIT_VISIBILITY, 0);
            pool.runUntil(3_600_000);
            System.out.printf("  %-26s | %,24d | %,d (%.0f%%)%n", String.format("%,d s", vis / 1000), pool.succeeded, pool.duplicates(), 100.0 * pool.duplicates() / 200);
        }
        System.out.print("""
                » O processamento leva de 15 a 45 s. Com prazo de 20 s, a mensagem volta a ficar visível no meio do
                  trabalho, outro worker a pega e os dois terminam: fatura enviada duas vezes.
                » A regra: visibility timeout acima do pior tempo de processamento, ou um "heartbeat" que estende o
                  prazo enquanto o trabalho roda (changeVisibility). E, como a entrega é "pelo menos uma vez" de
                  qualquer jeito, o consumidor precisa ser idempotente.
                """.indent(2));
    }

    /** O serviço de pagamento fica fora por 60 s. Mensagens boas vão parar na DLQ? */
    static void scenario5_transientOutage() {
        title("Cenário 5 — Falha transitória: a API de pagamento fica fora por 60 s (300 mensagens, maxReceiveCount 5)");
        System.out.printf("  %-38s | %-20s | %s%n", "política de retry", "na DLQ (eram boas)", "processadas");
        record P(String name, OnFailure f, long vis, long base) {}
        for (P p : List.of(new P("esperar o visibility timeout (5 s)", OnFailure.WAIT_VISIBILITY, 5_000, 0),
                new P("backoff curto (2, 4, 8, 16 s)", OnFailure.BACKOFF, 30_000, 2_000),
                new P("backoff longo (8, 16, 32, 64 s)", OnFailure.BACKOFF, 30_000, 8_000))) {
            WorkerPool pool = new WorkerPool(4);
            MessageQueue dlq = new MessageQueue("dlq", false, 0, null, () -> pool.now, SILENT);
            MessageQueue q = new MessageQueue("cobranças", false, 5, dlq, () -> pool.now, SILENT);
            for (int i = 0; i < 300; i++) q.send("cobrança-" + i);
            pool.start(5, q, dlq, (m, n, t) -> t < 60_000 ? Outcome.TRANSIENT : Outcome.OK, 100, p.vis(), p.f(), p.base());
            pool.runUntil(1_200_000);
            System.out.printf("  %-38s | %,20d | %s%n", p.name(), dlq.size(), pool.succeeded == 0 ? "nenhuma passou" : String.format("%d passaram; a última em t=%,.0f s", pool.succeeded, pool.lastSuccessAt / 1000.0));
        }
        System.out.print("""
                » Com retry a cada 5 s, as 5 tentativas acontecem dentro dos 60 s de queda: as mensagens vão para a
                  DLQ sem nunca terem tido chance. A DLQ fica cheia de falsos positivos e alguém vai ter que reenviar.
                » Backoff curto não basta: 2 + 4 + 8 + 16 s (com jitter) ainda põem a 5ª tentativa dentro da queda.
                » Com 8 + 16 + 32 + 64 s (cada espera sorteada entre metade e o total), a 5ª tentativa cai entre 60
                  e 120 s, depois que a API volta, e todas passam. O jitter evita que voltem juntas (exemplo 08).
                » A regra: a soma das esperas antes da última tentativa precisa ser maior que a queda que você
                  quer tolerar. Caso contrário, a DLQ vira um depósito de mensagens boas.
                """.indent(2));
    }

    /** Erros permanentes vão direto para a DLQ; depois da correção, redrive. */
    static void scenario6_classifyAndRedrive() {
        title("Cenário 6 — Classificar o erro e fazer redrive depois da correção (500 cadastros)");
        WorkerPool pool = new WorkerPool(5);
        MessageQueue dlq = new MessageQueue("dlq", false, 0, null, () -> pool.now, SILENT);
        MessageQueue q = new MessageQueue("cadastros", false, 5, dlq, () -> pool.now, SILENT);
        for (int i = 0; i < 500; i++) q.send(i % 33 == 0 ? "cadastro-" + i + "-cpf-com-ponto" : "cadastro-" + i);
        boolean[] fixed = {false};
        WorkerPool.Handler handler = (m, n, t) -> {
            if (m.body().endsWith("cpf-com-ponto") && !fixed[0]) return Outcome.PERMANENT;  // bug de validação
            return pool.rng().nextDouble() < 0.10 ? Outcome.TRANSIENT : Outcome.OK;           // 10% de erro de rede
        };
        pool.start(4, q, dlq, handler, 100, 30_000, OnFailure.BACKOFF_AND_SPLIT, 1_000);
        pool.runUntil(300_000);
        System.out.printf("  Primeira passada: %d cadastros feitos · %d na DLQ · %,d tentativas no total%n", pool.succeeded, dlq.size(), pool.attempts);
        System.out.println("    » erros de rede (transitórios) foram repetidos com backoff e passaram;");
        System.out.println("    » \"CPF com ponto\" (permanente) foi para a DLQ na 1ª tentativa: repetir não mudaria nada.");
        System.out.println("  Alguém olha a DLQ, corrige a validação, faz deploy e reenvia (redrive):");
        fixed[0] = true;
        int moved = dlq.redriveTo(q);
        long before = pool.succeeded;
        pool.runUntil(600_000);
        System.out.printf("  Redrive: %d mensagens de volta à fila → %d processadas · DLQ: %d · total feito: %d de 500%n",
                moved, pool.succeeded - before, dlq.size(), pool.successesPerBody.size());
        System.out.println("  » Redrive só depois da correção, e só com consumidor idempotente: algumas dessas mensagens podem");
        System.out.println("    ter sido processadas em parte antes de falhar.");
    }
}
