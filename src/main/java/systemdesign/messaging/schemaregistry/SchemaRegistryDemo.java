package systemdesign.messaging.schemaregistry;

import static systemdesign.common.Console.title;
import static systemdesign.messaging.schemaregistry.Schema.alias;
import static systemdesign.messaging.schemaregistry.Schema.f;

import systemdesign.messaging.schemaregistry.Compatibility.Mode;
import systemdesign.messaging.schemaregistry.Schema.Type;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Demo de schema registry e evolução de eventos em 8 cenários: registro e formato no fio, matriz de
 * compatibilidade, armadilha do modo não transitivo, resolução writer × reader, cache do cliente,
 * estratégias de subject, upcasting num event store e ordem de deploy. Tudo em memória, sem aleatoriedade.
 * Acompanhe com docs/messaging/81-schema-registry.html.
 */
public class SchemaRegistryDemo {

    static final Schema PEDIDO_V1 = Schema.of("Pedido",
            f("id", Type.LONG), f("cliente", Type.STRING), f("total", Type.DOUBLE), f("itens", Type.INT, 1));

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_registryAndWire();
        scenario2_matrix();
        scenario3_transitive();
        scenario4_resolution();
        scenario5_cache();
        scenario6_subjectStrategy();
        scenario7_upcasting();
        scenario8_rollout();
    }

    static Map<String, Object> rec(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static String hex(byte[] b, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, b.length); i++) sb.append(String.format("%02x ", b[i]));
        return sb.toString().trim();
    }

    static String res(SchemaRegistry.Result r) {
        return r.ok() ? String.format("id %d, versão %d%s", r.id(), r.version(), r.existing() ? " (já existia, nada muda)" : r.reusedId() ? " (id reaproveitado)" : "")
                : "RECUSADO: " + r.problems().get(0);
    }

    /** Subjects, versões e ids globais; o id viaja em 5 bytes na frente de cada mensagem. */
    static void scenario1_registryAndWire() {
        title("Cenário 1 — Registro e formato no fio");
        SchemaRegistry reg = new SchemaRegistry();
        Schema v2 = PEDIDO_V1.add(f("cupom", Type.STRING, ""));
        System.out.printf("  register(pedidos-value, v1)        → %s%n", res(reg.register("pedidos-value", PEDIDO_V1)));
        System.out.printf("  register(pedidos-value, v1 de novo) → %s%n", res(reg.register("pedidos-value", PEDIDO_V1)));
        System.out.printf("  register(pedidos-value, v1 + cupom) → %s%n", res(reg.register("pedidos-value", v2)));
        System.out.printf("  register(auditoria-value, v1)      → %s%n", res(reg.register("auditoria-value", PEDIDO_V1)));
        System.out.println("  O id é global: o mesmo esquema em outro subject reaproveita o id 1, com versão própria.");
        Map<String, Object> r = rec("id", 1234567L, "cliente", "ana@exemplo.com", "total", 189.9, "itens", 3);
        byte[] body = Codec.encode(PEDIDO_V1, r);
        byte[] msg = Codec.frame(1, body);
        int json = Codec.json(PEDIDO_V1, r).getBytes(StandardCharsets.UTF_8).length;
        System.out.println();
        System.out.println("  " + Codec.json(PEDIDO_V1, r));
        System.out.printf("  JSON com nomes de campo:        %3d bytes%n", json);
        System.out.printf("  binário (só valores, em ordem): %3d bytes%n", body.length);
        System.out.printf("  + cabeçalho (mágico + id):      %3d bytes  → %s ...%n", msg.length, hex(msg, 8));
        System.out.printf("  %.0f%% do tamanho do JSON. Sem o esquema do id 1, os bytes não dizem nada: é o registro que dá sentido a eles.%n",
                100.0 * msg.length / json);
    }

    record Change(String label, Schema next) { }

    static List<Change> changes() {
        Schema v = PEDIDO_V1;
        return List.of(
                new Change("adicionar campo com default", v.add(f("cupom", Type.STRING, ""))),
                new Change("adicionar campo sem default", v.add(f("cupom", Type.STRING))),
                new Change("remover campo com default", v.remove("itens")),
                new Change("remover campo sem default", v.remove("cliente")),
                new Change("renomear campo", v.replace("cliente", f("email", Type.STRING))),
                new Change("renomear com alias", v.replace("cliente", alias(f("email", Type.STRING), "cliente"))),
                new Change("int → long (itens)", v.replace("itens", f("itens", Type.LONG, 1L))),
                new Change("long → int (id)", v.replace("id", f("id", Type.INT))),
                new Change("double → string (total)", v.replace("total", f("total", Type.STRING))));
    }

    static String verdict(Mode m, Schema next) {
        return Compatibility.check(m, next, List.of(PEDIDO_V1)).isEmpty() ? "aceita" : "RECUSA";
    }

    /** Cada mudança comum contra cada modo, a partir de Pedido v1. */
    static void scenario2_matrix() {
        title("Cenário 2 — Matriz de compatibilidade a partir de Pedido v1");
        System.out.println("  v1 = " + PEDIDO_V1);
        System.out.printf("  %-30s %-9s %-9s %-9s %-9s%n", "mudança", "BACKWARD", "FORWARD", "FULL", "NONE");
        int full = 0;
        for (Change c : changes()) {
            String f = verdict(Mode.FULL, c.next());
            if (f.equals("aceita")) full++;
            System.out.printf("  %-30s %-9s %-9s %-9s %-9s%n", c.label(),
                    verdict(Mode.BACKWARD, c.next()), verdict(Mode.FORWARD, c.next()), f, verdict(Mode.NONE, c.next()));
        }
        System.out.printf("  %d de %d mudanças passam em FULL. Motivos de algumas recusas:%n", full, changes().size());
        for (int i : new int[]{1, 3, 5, 6}) {
            Change c = changes().get(i);
            Mode m = Compatibility.check(Mode.BACKWARD, c.next(), List.of(PEDIDO_V1)).isEmpty() ? Mode.FORWARD : Mode.BACKWARD;
            System.out.printf("    %-28s %-8s %s%n", c.label(), m, Compatibility.check(m, c.next(), List.of(PEDIDO_V1)).get(0));
        }
    }

    /** BACKWARD só compara com a última versão: três passos aceitos podem quebrar a leitura da v1. */
    static void scenario3_transitive() {
        title("Cenário 3 — BACKWARD × BACKWARD_TRANSITIVE: duas mudanças, cada uma \"compatível\"");
        Schema v1 = Schema.of("Cliente", f("id", Type.LONG), f("plano", Type.STRING));
        Schema v2 = v1.remove("plano");
        Schema v3 = v2.add(f("plano", Type.INT, 0));
        System.out.println("  v1 = " + v1);
        System.out.println("  v2 = " + v2 + "   (remove plano)");
        System.out.println("  v3 = " + v3 + "   (plano volta, agora int)");
        for (Mode m : new Mode[]{Mode.BACKWARD, Mode.BACKWARD_TRANSITIVE}) {
            SchemaRegistry reg = new SchemaRegistry();
            reg.setMode("clientes-value", m);
            reg.register("clientes-value", v1);
            reg.register("clientes-value", v2);
            System.out.printf("  %-20s v3 → %s%n", m, res(reg.register("clientes-value", v3)));
        }
        Map<String, Object> old = rec("id", 7L, "plano", "ouro");
        try {
            Codec.decode(v1, v3, Codec.encode(v1, old), 0);
            System.out.println("  consumidor v3 leu um evento v1");
        } catch (Codec.IncompatibleException e) {
            System.out.println("  Com BACKWARD, a v3 entra e um consumidor v3 que relê o tópico desde o início falha no 1º evento v1: " + e.getMessage());
        }
        System.out.println("  Tópico com retenção longa, compactado ou relido do início: use *_TRANSITIVE.");
    }

    /** O leitor usa o próprio esquema; o do escritor vem do registro pelo id. */
    static void scenario4_resolution() {
        title("Cenário 4 — Resolução writer × reader: quem lê com qual esquema");
        Schema v2 = PEDIDO_V1.add(f("cupom", Type.STRING, ""));
        Schema v3 = v2.replace("itens", f("itens", Type.LONG, 1L));
        System.out.println("  v1 = " + PEDIDO_V1);
        System.out.println("  v2 = " + v2 + "   (+ cupom com default)");
        System.out.println("  v3 = " + v3 + "   (itens int → long)");
        Map<String, Object> r1 = rec("id", 42L, "cliente", "bia@exemplo.com", "total", 59.9, "itens", 2);
        Map<String, Object> r2 = rec("id", 43L, "cliente", "caio@exemplo.com", "total", 120.0, "itens", 5, "cupom", "NATAL10");
        Map<String, Object> r3 = rec("id", 44L, "cliente", "duda@exemplo.com", "total", 35.5, "itens", 9L, "cupom", "");
        record Case(String label, Schema w, Schema r, Map<String, Object> data) { }
        for (Case c : List.of(new Case("produtor v1 → consumidor v2", PEDIDO_V1, v2, r1),
                new Case("produtor v2 → consumidor v1", v2, PEDIDO_V1, r2),
                new Case("produtor v1 → consumidor v3", PEDIDO_V1, v3, r1),
                new Case("produtor v3 → consumidor v1", v3, PEDIDO_V1, r3))) {
            byte[] body = Codec.encode(c.w(), c.data());
            try {
                Codec.Decoded d = Codec.decode(c.w(), c.r(), body, 0);
                System.out.printf("  %-28s %2d bytes → %s%n", c.label(), body.length, d.value());
                System.out.printf("  %-28s default: %s · ignorados: %s · promovidos: %s%n", "",
                        d.defaulted(), d.ignored(), d.promoted());
            } catch (Codec.IncompatibleException e) {
                System.out.printf("  %-28s %2d bytes → FALHA: %s%n", c.label(), body.length, e.getMessage());
            }
        }
        System.out.println("  Campo novo: o leitor velho ignora, o novo usa o default. Alargar o tipo (int → long) só funciona num sentido.");
    }

    /** Sem cache, cada mensagem custa uma consulta ao registro; com cache, uma por id por instância. */
    static void scenario5_cache() {
        title("Cenário 5 — Cache no cliente: 10.000 mensagens, 3 versões, 4 consumidores");
        Schema v1 = PEDIDO_V1;
        Schema v2 = v1.add(f("cupom", Type.STRING, ""));
        Schema v3 = v2.add(f("canal", Type.STRING, "web"));
        Schema v4 = v3.add(f("moeda", Type.STRING, "BRL"));
        for (boolean cache : new boolean[]{false, true}) {
            SchemaRegistry reg = new SchemaRegistry();
            List<Serde.Serializer> prods = new ArrayList<>();
            for (Schema s : List.of(v1, v2, v3)) prods.add(new Serde.Serializer(reg, "pedidos-value", s, true, true));
            List<Serde.Deserializer> cons = new ArrayList<>();
            for (int c = 0; c < 4; c++) cons.add(new Serde.Deserializer(reg, v3, cache));
            Map<String, Object> r = rec("id", 1L, "cliente", "x@exemplo.com", "total", 10.0, "itens", 1);
            for (int i = 0; i < 10_000; i++) {
                int v = i % 10 < 5 ? 0 : i % 10 < 8 ? 1 : 2;
                cons.get(i % 4).deserialize(prods.get(v).serialize(r));
            }
            long consCalls = cons.stream().mapToLong(d -> d.registryCalls).sum();
            long prodCalls = reg.calls - consCalls;
            // fase 2: v4 é registrada, o registro cai, chegam 2.000 mensagens (1 em cada 10 é v4)
            Serde.Serializer p4 = new Serde.Serializer(reg, "pedidos-value", v4, true, true);
            p4.serialize(r);
            reg.down = true;
            int fails = 0;
            for (int i = 0; i < 2_000; i++) {
                int v = i % 10;
                byte[] m = v == 0 ? p4.serialize(r) : prods.get(v < 5 ? 0 : v < 8 ? 1 : 2).serialize(r);
                try {
                    cons.get(i % 4).deserialize(m);
                } catch (IllegalStateException e) {
                    fails++;
                }
            }
            System.out.printf("  %-10s consultas dos consumidores: %,6d · dos produtores: %d · registro fora do ar: %,d de 2.000 falham%n",
                    cache ? "com cache" : "sem cache", consCalls, prodCalls, fails);
        }
        System.out.println("  Com cache, só o id novo (v4, que nenhum consumidor tinha visto) depende do registro estar de pé.");
    }

    /** A estratégia de subject decide se um tópico aceita vários tipos de evento. */
    static void scenario6_subjectStrategy() {
        title("Cenário 6 — Estratégia de subject: dois eventos no tópico \"pedidos\", um deles também em \"auditoria\"");
        Schema criado = Schema.of("PedidoCriado", f("pedidoId", Type.LONG), f("total", Type.DOUBLE));
        Schema cancelado = Schema.of("PedidoCancelado", f("pedidoId", Type.LONG), f("motivo", Type.STRING));
        Schema criadoV2 = criado.add(f("moeda", Type.STRING, "BRL"));
        record Reg(String topic, Schema s, String label) { }
        List<Reg> steps = List.of(new Reg("pedidos", criado, "PedidoCriado"), new Reg("pedidos", cancelado, "PedidoCancelado"),
                new Reg("auditoria", criado, "PedidoCriado"), new Reg("pedidos", criadoV2, "PedidoCriado + moeda"));
        for (SubjectStrategy st : SubjectStrategy.values()) {
            SchemaRegistry reg = new SchemaRegistry();
            System.out.println("  " + st);
            for (Reg r : steps) {
                String subj = st.subject(r.topic(), r.s());
                System.out.printf("    %-10s %-21s subject %-25s → %s%n", r.topic(), r.label(), subj, res(reg.register(subj, r.s())));
            }
            StringBuilder sb = new StringBuilder();
            reg.subjects.forEach((k, v) -> sb.append(k).append(" v").append(v.size()).append("  "));
            System.out.println("    subjects: " + sb.toString().trim());
        }
        System.out.println("  TopicName: um tipo por tópico. RecordName: o tipo evolui igual em todo tópico. TopicRecordName: vários tipos, evolução por tópico.");
    }

    /** Mudança de significado não se resolve com default: o event store faz upcast na leitura. */
    static void scenario7_upcasting() {
        title("Cenário 7 — Upcasting num event store: 1.000 eventos PagamentoRecebido em 3 versões");
        Schema v1 = Schema.of("PagamentoRecebido", f("pedidoId", Type.LONG), f("valor", Type.DOUBLE));
        Schema v2 = v1.add(f("moeda", Type.STRING, "BRL"));
        Schema v3 = Schema.of("PagamentoRecebido", f("pedidoId", Type.LONG), f("valorCentavos", Type.LONG), f("moeda", Type.STRING, "BRL"));
        System.out.println("  v1 = " + v1);
        System.out.println("  v2 = " + v2);
        System.out.println("  v3 = " + v3 + "   (reais em double → centavos em long)");
        System.out.println("  registro (BACKWARD), v3 sobre v2: " + Compatibility.check(Mode.BACKWARD, v3, List.of(v1, v2)));
        Schema v3d = Schema.of("PagamentoRecebido", f("pedidoId", Type.LONG), f("valorCentavos", Type.LONG, 0L), f("moeda", Type.STRING, "BRL"));
        Codec.Decoded wrong = Codec.decode(v1, v3d, Codec.encode(v1, rec("pedidoId", 1L, "valor", 59.9)), 0);
        System.out.println("  com valorCentavos default 0, o registro aceita: " + Compatibility.check(Mode.BACKWARD_TRANSITIVE, v3d, List.of(v1, v2))
                + " — e um pagamento v1 de R$ 59,90 é lido como " + wrong.value());
        List<Upcaster.Event> store = new ArrayList<>();
        long expected = 0;
        for (int i = 0; i < 1_000; i++) {
            long cents = 1_000 + (i % 400) * 25L;                       // R$ 10,00 a R$ 109,75
            expected += cents;
            int v = i < 600 ? 1 : i < 850 ? 2 : 3;
            Map<String, Object> d = v == 3 ? rec("pedidoId", (long) i, "valorCentavos", cents, "moeda", "BRL")
                    : v == 2 ? rec("pedidoId", (long) i, "valor", cents / 100.0, "moeda", "BRL")
                    : rec("pedidoId", (long) i, "valor", cents / 100.0);
            store.add(new Upcaster.Event(v, d));
        }
        Upcaster up = new Upcaster(3)
                .step(1, d -> { d.put("moeda", "BRL"); return d; })
                .step(2, d -> {
                    double valor = (Double) d.remove("valor");
                    Map<String, Object> n = rec("pedidoId", d.get("pedidoId"), "valorCentavos", Math.round(valor * 100), "moeda", d.get("moeda"));
                    return n;
                });
        long sum = 0;
        for (Upcaster.Event e : store) sum += (Long) up.upcast(e).data().get("valorCentavos");
        System.out.printf("  replay com upcast: %,d passos de upcast (600 × 2 + 250 × 1) · soma %,d centavos · confere: %s%n",
                up.applied, sum, sum == expected ? "sim" : "NÃO");
        int replays = 20;
        System.out.printf("  %d replays (projeções reconstruídas): upcast na leitura = %,d passos · migrar o store uma vez = %,d eventos reescritos%n",
                replays, up.applied * replays, 850);
        System.out.println("  Upcast preserva o histórico imutável; migrar reescreve o passado mas deixa a leitura simples. Ligação com o exemplo 16.");
    }

    /** Ordem segura de deploy por modo: BACKWARD → consumidores primeiro; FORWARD → produtores primeiro. */
    static void scenario8_rollout() {
        title("Cenário 8 — Ordem de deploy: 4 produtores, 4 consumidores, 1.440 mensagens durante a troca");
        Schema v = PEDIDO_V1;
        record Case(String label, Schema next) { }
        System.out.printf("  %-34s %-9s %-9s %16s %16s%n", "mudança", "BACKWARD", "FORWARD", "consumid. antes", "produtores antes");
        for (Case c : List.of(new Case("remover cliente (sem default)", v.remove("cliente")),
                new Case("adicionar canal (sem default)", v.add(f("canal", Type.STRING))),
                new Case("adicionar cupom (com default)", v.add(f("cupom", Type.STRING, ""))))) {
            Rollout.Result cf = Rollout.run(v, c.next(), true), pf = Rollout.run(v, c.next(), false);
            System.out.printf("  %-34s %-9s %-9s %,9d falhas %,9d falhas%n", c.label(), verdict(Mode.BACKWARD, c.next()),
                    verdict(Mode.FORWARD, c.next()), cf.failures(), pf.failures());
        }
        Rollout.Result bad = Rollout.run(v, v.remove("cliente"), false);
        StringBuilder sb = new StringBuilder();
        for (int x : bad.perStep()) sb.append(x).append(' ');
        System.out.println("  falhas por etapa (remover cliente, produtores antes): " + sb.toString().trim());
        System.out.println("  BACKWARD garante: consumidor novo lê dado velho → atualize consumidores antes. FORWARD: o contrário. FULL: qualquer ordem.");
    }
}
