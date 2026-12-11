package systemdesign.observability.logs;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Gera eventos de log sintéticos de um conjunto de serviços.
 *
 * Premissas (declaradas): 20 serviços; distribuição normal de níveis DEBUG 60%, INFO 30%, WARN 7%, ERROR 3%;
 * durante um incidente o volume sobe e a fração de WARN/ERROR cresce (retentativas, timeouts, stack traces).
 * 1 em cada 50 mensagens carrega um e-mail de cliente (dado sensível que deveria ser mascarado).
 * 1 em cada 200 eventos é de auditoria ("usuário X alterou permissão de Y"), que não pode ser descartado.
 */
final class LogGen {

    enum Level { DEBUG, INFO, WARN, ERROR }

    record Event(long ts, String service, Level level, String traceId, String msg, boolean audit, boolean hasPii) {
        /** Linha estruturada (JSON), como um agente moderno grava. */
        String json() {
            return "{\"ts\":" + ts + ",\"service\":\"" + service + "\",\"level\":\"" + level + "\",\"trace_id\":\"" + traceId
                    + "\",\"audit\":" + audit + ",\"msg\":\"" + msg.replace("\"", "'") + "\"}";
        }

        /** Linha de texto livre, no formato "clássico" que um regex precisa adivinhar. */
        String text() {
            return ts + " [" + level + "] " + service + " trace=" + traceId + " - " + msg;
        }
    }

    static final String[] SERVICES = new String[20];
    static {
        String[] base = {"checkout", "pagamentos", "estoque", "catalogo", "busca", "carrinho", "frete", "usuarios", "login", "notificacoes",
                "avaliacoes", "cupons", "recomendacao", "pedidos", "gateway", "fiscal", "antifraude", "relatorios", "imagens", "suporte"};
        System.arraycopy(base, 0, SERVICES, 0, 20);
    }

    private static final String[] DEBUG_MSG = {"cache hit chave=%d", "consulta sql em %d ms", "abrindo conexão do pool id=%d", "fila tamanho=%d"};
    private static final String[] INFO_MSG = {"pedido %d criado", "requisição GET /api/itens/%d 200", "usuário %d autenticado", "pagamento %d aprovado"};
    private static final String[] WARN_MSG = {"retentativa %d para estoque", "latência alta %d ms", "pool quase esgotado em uso=%d"};
    private static final String[] ERROR_MSG = {"timeout ao chamar pagamentos após %d ms", "conexão recusada pelo banco tentativa=%d", "falha ao gravar pedido %d"};

    private final Random rnd;
    private long seq;

    LogGen(long seed) {
        this.rnd = new Random(seed);
    }

    /** Eventos de um segundo: {@code rate} eventos; em incidente, mais WARN/ERROR. */
    List<Event> second(long t, int rate, boolean incident) {
        List<Event> out = new ArrayList<>(rate);
        for (int i = 0; i < rate; i++) out.add(next(t, incident));
        return out;
    }

    Event next(long t, boolean incident) {
        seq++;
        double r = rnd.nextDouble();
        Level lv;
        if (incident) lv = r < 0.40 ? Level.DEBUG : r < 0.60 ? Level.INFO : r < 0.80 ? Level.WARN : Level.ERROR;
        else lv = r < 0.60 ? Level.DEBUG : r < 0.90 ? Level.INFO : r < 0.97 ? Level.WARN : Level.ERROR;
        String svc = SERVICES[rnd.nextInt(SERVICES.length)];
        String trace = String.format("%016x", rnd.nextLong() & 0xffffffffffffL);
        String[] pool = switch (lv) { case DEBUG -> DEBUG_MSG; case INFO -> INFO_MSG; case WARN -> WARN_MSG; case ERROR -> ERROR_MSG; };
        String msg = String.format(pool[rnd.nextInt(pool.length)], rnd.nextInt(100_000));
        boolean pii = rnd.nextInt(50) == 0;
        if (pii) msg += " cliente=cliente" + rnd.nextInt(100_000) + "@exemplo.com.br";
        boolean audit = rnd.nextInt(200) == 0;
        if (audit) { lv = Level.INFO; msg = "AUDIT usuário " + rnd.nextInt(1000) + " alterou permissão de " + rnd.nextInt(1000); pii = false; }
        return new Event(t, svc, lv, trace, msg, audit, pii);
    }

    Random rnd() {
        return rnd;
    }
}
