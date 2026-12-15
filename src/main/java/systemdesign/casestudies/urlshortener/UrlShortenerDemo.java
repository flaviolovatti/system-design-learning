package systemdesign.casestudies.urlshortener;

import static systemdesign.common.Console.title;

import systemdesign.ratelimiting.common.FakeClock;
import systemdesign.ratelimiting.tokenbucket.TokenBucketRateLimiter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Estudo de caso: um encurtador de URL (bit.ly, tinyurl), de ponta a ponta, em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/25-url-shortener.html.
 */
public class UrlShortenerDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_hashCollisions();
        scenario3_counter();
        scenario4_distributedIds();
        scenario5_cacheAndShards();
        scenario6_redirectsAndClicks();
        scenario7_abuseAndExpiration();
    }

    /** Conta de guardanapo: tudo que se precisa decidir sai daqui. */
    static void scenario1_estimates() {
        title("Cenário 1 — Estimativas: 100 milhões de links novos por mês, 100 leituras por escrita, 5 anos");
        double perMonth = 100e6, secondsPerMonth = 30 * 86_400.0, readsPerWrite = 100, years = 5, bytesPerLink = 500, peak = 3;
        double writes = perMonth / secondsPerMonth, reads = writes * readsPerWrite;
        double total = perMonth * 12 * years, storage = total * bytesPerLink;
        System.out.printf("  escritas: %,.0f/s em média · %,.0f/s no pico (%.0fx)%n", writes, writes * peak, peak);
        System.out.printf("  leituras: %,.0f/s em média · %,.0f/s no pico%n", reads, reads * peak);
        System.out.printf("  links em 5 anos: %,.0f · %.1f TB a %,.0f bytes por link (URL, código, dono, datas)%n", total, storage / 1e12, bytesPerLink);
        System.out.printf("  links criados por dia: %,.0f → %.2f GB por dia%n", perMonth / 30, perMonth / 30 * bytesPerLink / 1e9);
        System.out.println();
        System.out.printf("  %-10s %22s %18s %26s%n", "tamanho", "códigos possíveis", "ocupação em 5 anos", "colisões se for hash truncado");
        for (int len = 5; len <= 8; len++) {
            double space = Math.pow(62, len);
            System.out.printf("  %-10s %22s %17.2f%% %26s%n", len + " chars", String.format("%,.0f", space), 100 * total / space,
                    String.format("%,.0f", total * total / (2 * space)));
        }
        System.out.println("  » 6 caracteres já cabem (56,8 bilhões > 6 bilhões), mas só com um gerador sem colisão (contador).");
        System.out.println("  » Com hash truncado, nem 8 caracteres evitam colisões: elas crescem com n², não com n.");
        System.out.println("  » Leitura domina 100 para 1: o desenho é sobre servir redirecionamentos rápido, não sobre gravar.");
    }

    /** Hash da URL truncado: o paradoxo do aniversário, medido. */
    static void scenario2_hashCollisions() {
        title("Cenário 2 — Hash truncado (MD5 → base62): colisões medidas com 1 milhão de URLs");
        int n = 1_000_000;
        System.out.printf("  %-10s %16s %16s %16s%n", "tamanho", "espaço", "colisões medidas", "teoria n²/2N");
        for (int len = 4; len <= 7; len++) {
            Set<String> seen = new HashSet<>(n * 2);
            int collisions = 0;
            for (int i = 0; i < n; i++) if (!seen.add(CodeGenerators.hashCode(url(i), len, 0))) collisions++;
            double space = Base62.space(len);
            double theory = n - space * (1 - Math.exp(-n / space));
            System.out.printf("  %-10s %16s %16s %16s%n", len + " chars", fmt((long) space), fmt(collisions), fmt(Math.round(theory)));
        }
        Map<String, String> db = new HashMap<>();
        long retries = 0, lookups = 0;
        for (int i = 0; i < n; i++) {
            String u = url(i);
            for (int attempt = 0; ; attempt++) {
                String code = CodeGenerators.hashCode(u, 5, attempt);
                lookups++;
                String owner = db.get(code);
                if (owner == null) { db.put(code, u); break; }
                if (owner.equals(u)) break;
                retries++;
            }
        }
        System.out.printf("  com 5 chars e nova tentativa com sal: %s retentativas, %s consultas ao banco para 1 milhão de links%n", fmt(retries), fmt(lookups));
        System.out.printf("  a mesma URL de novo → mesmo código: %s = %s%n", CodeGenerators.hashCode(url(7), 7, 0), CodeGenerators.hashCode(url(7), 7, 0));
        System.out.println("  » Toda criação precisa consultar o banco (\"este código já existe?\"), e duas criações simultâneas");
        System.out.println("    podem passar na consulta ao mesmo tempo: só uma constraint UNIQUE no código garante.");
    }

    /** Contador + base62: sem colisão, mas previsível. Embaralhar resolve a previsibilidade. */
    static void scenario3_counter() {
        title("Cenário 3 — Contador + base62: zero colisões, mas dá para adivinhar o próximo");
        System.out.printf("  %-12s %-12s %-14s%n", "id", "base62", "embaralhado");
        for (long id : new long[]{1, 2, 3, 1_000, 1_001, 1_000_000, 56_800_235_583L}) {
            System.out.printf("  %-12s %-12s %-14s%n", fmt(id), Base62.encode(id), CodeGenerators.Scrambler.encode(id));
        }
        Set<String> seen = new HashSet<>();
        int dup = 0, roundTripErrors = 0;
        for (long id = 1; id <= 1_000_000; id++) {
            String c = CodeGenerators.Scrambler.encode(id);
            if (!seen.add(c)) dup++;
            if (CodeGenerators.Scrambler.decode(c) != id) roundTripErrors++;
        }
        System.out.printf("  1 milhão de ids embaralhados: %d colisões, %d erros ao desfazer (código → id)%n", dup, roundTripErrors);
        System.out.println("  » \"g8\" é o link 1.000; quem recebe um link sabe que \"g9\" existe e que o serviço tem ~1.000 links.");
        System.out.println("  » Embaralhar com (A·id + B) mod 62⁷ é uma bijeção: continua sem colisão e esconde a ordem.");
        System.out.println("    Não é segurança: um link privado precisa de código aleatório longo ou de autenticação.");
        System.out.println("  » O problema que sobra é o contador ÚNICO: todo servidor precisa falar com ele (cenário 4).");
    }

    /** Snowflake e blocos pré-alocados: ids únicos sem um contador central no caminho de cada escrita. */
    static void scenario4_distributedIds() {
        title("Cenário 4 — Gerar ids sem coordenação: Snowflake e blocos pré-alocados");
        long[] clock = {CodeGenerators.Snowflake.EPOCH_MS + 300L * 86_400_000};   // um dia de outubro de 2026
        List<CodeGenerators.Snowflake> machines = List.of(new CodeGenerators.Snowflake(1, () -> clock[0]),
                new CodeGenerators.Snowflake(2, () -> clock[0]), new CodeGenerators.Snowflake(3, () -> clock[0]));
        System.out.println("  Snowflake: 41 bits de tempo (ms) | 10 bits de máquina | 12 bits de sequência");
        for (int i = 0; i < 4; i++) {
            CodeGenerators.Snowflake m = machines.get(i % 3);
            long id = m.next();
            System.out.printf("    id %,d → tempo %s · máquina %d · seq %d → código %s (%d chars)%n", id,
                    java.time.Instant.ofEpochMilli(CodeGenerators.Snowflake.timestampOf(id)), CodeGenerators.Snowflake.machineOf(id),
                    CodeGenerators.Snowflake.sequenceOf(id), Base62.encode(id), Base62.encode(id).length());
            if (i == 2) clock[0]++;
        }
        CodeGenerators.Snowflake burst = new CodeGenerators.Snowflake(7, () -> clock[0]);
        long prev = -1;
        boolean ordered = true;
        for (int i = 0; i < 10_000; i++) { long id = burst.next(); ordered &= id > prev; prev = id; }
        System.out.printf("  rajada de 10.000 ids no mesmo ms numa máquina: %d vezes a sequência esgotou (4.096/ms) e o id avançou para o ms seguinte%n", burst.sequenceOverflows);
        CodeGenerators.Snowflake skew = new CodeGenerators.Snowflake(8, () -> clock[0]);
        for (int i = 0; i < 100; i++) skew.next();
        long before = skew.next();
        clock[0] -= 5;                                         // NTP ajusta o relógio 5 ms para trás
        Set<Long> ids = new HashSet<>();
        long last = before;
        boolean monotonic = true;
        for (int i = 0; i < 1_000; i++) { long id = skew.next(); monotonic &= id > last; last = id; ids.add(id); }
        System.out.printf("  relógio volta 5 ms: %d ids gerados com ele atrasado (usam o último instante já emitido), todos crescentes: %s, todos únicos: %s%n",
                skew.idsWhileClockBehind, monotonic && ordered ? "sim" : "NÃO", ids.size() == 1_000 ? "sim" : "NÃO");
        System.out.println();
        CodeGenerators.BlockAllocator alloc = new CodeGenerators.BlockAllocator(1_000);
        List<CodeGenerators.BlockAllocator.Server> servers = new ArrayList<>();
        for (int i = 0; i < 4; i++) servers.add(alloc.server());
        Set<Long> all = new HashSet<>();
        long lost = 0;
        for (int i = 0; i < 1_000_000; i++) {
            if (i == 500_123) lost = servers.get(2).crash();
            all.add(servers.get(i % 4).nextId());
        }
        System.out.printf("  blocos de 1.000, 4 servidores, 1 milhão de links: %s idas ao contador central (em vez de 1 milhão)%n", fmt(alloc.centralCalls));
        System.out.printf("  o servidor 3 cai no meio: %d ids da faixa dele nunca serão usados · ids repetidos: %d%n", lost, 1_000_000 - all.size());
        System.out.println("  » Snowflake: zero coordenação, mas código de 10 a 11 caracteres e dependência do relógio.");
        System.out.println("  » Blocos: códigos curtos (o contador cresce devagar) e o contador central sai do caminho de cada escrita.");
    }

    /** Leitura: Zipf + cache LRU na frente de 4 shards. */
    static void scenario5_cacheAndShards() {
        title("Cenário 5 — Leitura: 1 milhão de links em 4 shards, 2 milhões de redirecionamentos (Zipf, s = 1)");
        int links = 1_000_000, requests = 2_000_000;
        Zipf zipf = new Zipf(links, 1.0, 5);
        System.out.printf("  os 1.000 links mais populares (0,1%%) recebem %.0f%% dos cliques; o mais popular, %.1f%%%n", 100 * zipf.shareOfTop(1_000), 100 * zipf.shareOfTop(1));
        System.out.printf("  %-24s %14s %20s %22s%n", "cache LRU", "taxa de acerto", "leituras no banco", "shard mais carregado");
        String[] codes = new String[links];
        for (int i = 0; i < links; i++) codes[i] = CodeGenerators.Scrambler.encode(i + 1);
        for (int cacheSize : new int[]{0, 1_000, 10_000, 100_000}) {
            ShortenerService svc = new ShortenerService(4, cacheSize, false);
            for (int i = 0; i < links; i++) svc.save(new ShortenerService.Link(codes[i], url(i), 0));
            Zipf traffic = new Zipf(links, 1.0, 6);
            for (int r = 0; r < requests; r++) svc.redirect(codes[traffic.next()], "v", 0);
            long total = svc.totalShardReads(), max = svc.shardReads.values().stream().mapToLong(Long::longValue).max().orElse(0);
            String label = cacheSize == 0 ? "sem cache" : String.format("%s links (%s%%)", fmt(cacheSize), String.format("%.1f", 100.0 * cacheSize / links).replace(",0", ""));
            System.out.printf("  %-24s %13.1f%% %20s %15s (%.0f%%)%n", label, 100 * svc.cacheHitRatio(), fmt(total), fmt(max), 100.0 * max / Math.max(1, total));
            if (cacheSize == 0) {
                StringBuilder sb = new StringBuilder();
                svc.shardReads.keySet().forEach(s -> sb.append(s).append("=").append(fmt(svc.linksIn(s))).append(" "));
                System.out.println("    links por shard (consistent hashing, 100 vnodes): " + sb.toString().trim());
            }
        }
        System.out.println("  » Com 1% dos links em cache (10 mil entradas, ~5 MB a 500 bytes), mais da metade dos cliques nem chega ao banco;");
        System.out.println("    com 10%, três quartos. A cauda longa (cada link clicado uma ou duas vezes) é o que sobra para o banco.");
        System.out.println("  » Sem cache, o shard do link mais popular leva 38% das leituras; com cache, volta perto da fatia de links que ele tem (28%).");
    }

    /** 301 × 302 e a contagem de cliques fora do caminho do redirecionamento. */
    static void scenario6_redirectsAndClicks() {
        title("Cenário 6 — 301 × 302 e contagem de cliques assíncrona");
        System.out.println("  200 visitantes clicam 5 vezes cada no mesmo link (1.000 cliques):");
        for (boolean permanent : new boolean[]{true, false}) {
            ShortenerService svc = new ShortenerService(1, 0, permanent);
            svc.save(new ShortenerService.Link("aB3xK9q", "https://loja.exemplo.com/black-friday", 0));
            Map<String, String> browserCache = new HashMap<>();      // o navegador guarda redirecionamentos 301
            int served = 0;
            for (int v = 0; v < 200; v++) {
                for (int c = 0; c < 5; c++) {
                    String visitor = "v" + v;
                    if (browserCache.containsKey(visitor)) continue;   // nem pergunta ao servidor
                    ShortenerService.Redirect r = svc.redirect("aB3xK9q", visitor, 0);
                    served++;
                    if (r.status() == 301) browserCache.put(visitor, r.location());
                }
            }
            svc.drainClicks(100);
            System.out.printf("    %s: o servidor recebe %s requisições e conta %s cliques%n", permanent ? "301 (permanente)" : "302 (temporário)", fmt(served), fmt(svc.clickCounts.getOrDefault("aB3xK9q", 0L)));
        }
        int links = 100_000, requests = 2_000_000;
        String[] codes = new String[links];
        for (int i = 0; i < links; i++) codes[i] = CodeGenerators.Scrambler.encode(i + 1);
        System.out.println("  2 milhões de cliques em 100 mil links (Zipf): escritas no banco para manter o contador de cada link");
        ShortenerService svc = null;
        for (int batch : new int[]{1, 1_000, 100_000}) {
            svc = new ShortenerService(4, 1_000, false);
            for (int i = 0; i < links; i++) svc.save(new ShortenerService.Link(codes[i], url(i), 0));
            Zipf traffic = new Zipf(links, 1.0, 9);
            Random rnd = new Random(10);
            for (int r = 0; r < requests; r++) svc.redirect(codes[traffic.next()], "visitante-" + rnd.nextInt(300_000), 0);
            svc.drainClicks(batch);
            String label = batch == 1 ? "um UPDATE por clique" : "lotes de " + fmt(batch) + " pela fila";
            System.out.printf("    %-26s %,12d escritas%s%n", label, svc.dbWritesForClicks, batch == 1 ? "" : String.format(" (%.1fx menos)", (double) requests / svc.dbWritesForClicks));
        }
        long uniqueTop = svc.uniqueVisitors.get(codes[0]).size();
        System.out.printf("  visitantes únicos do link mais popular: %s (de %s cliques) · guardar o conjunto exato: ~%.1f MB · HyperLogLog: 12 KB por link%n",
                fmt(uniqueTop), fmt(svc.clickCounts.get(codes[0])), uniqueTop * 64 / 1e6);
        System.out.println("  » Com 301, o navegador guarda o destino e não volta: o servidor alivia, mas não conta cliques nem pode mudar o destino.");
        System.out.println("  » O lote só junta cliques do MESMO link: os populares viram uma escrita só, a cauda longa continua quase uma por clique.");
        System.out.println("  » O ganho principal é outro: o redirecionamento não espera escrita nenhuma, e um pico de cliques vira fila, não carga no banco.");
    }

    /** Proteção contra abuso na criação e links que expiram. */
    static void scenario7_abuseAndExpiration() {
        title("Cenário 7 — Abuso e expiração");
        FakeClock clock = new FakeClock();
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10, 1.0, clock);
        int spamOk = 0, normalOk = 0;
        for (int i = 0; i < 1_000; i++) {
            if (limiter.tryAcquire("robo").allowed()) spamOk++;
            if (i % 200 == 0 && limiter.tryAcquire("ana").allowed()) normalOk++;
            clock.advance(Duration.ofMillis(10));
        }
        System.out.printf("  criação limitada por usuário (token bucket: rajada de 10, 1 por segundo), durante 10 s:%n");
        System.out.printf("    robô: %d de 1.000 tentativas aceitas · ana: %d de 5 aceitas%n", spamOk, normalOk);
        ShortenerService svc = new ShortenerService(1, 100, false);
        long day = 86_400_000L;
        svc.save(new ShortenerService.Link("promo24", "https://loja.exemplo.com/promo", 2 * day));
        svc.save(new ShortenerService.Link("perm001", "https://exemplo.com/sobre", 0));
        for (long t : new long[]{day, 3 * day}) {
            System.out.printf("  dia %d: promo24 → %d · perm001 → %d%n", t / day, svc.redirect("promo24", "v", t).status(), svc.redirect("perm001", "v", t).status());
        }
        System.out.println("  » A expiração é conferida na leitura (410 Gone), inclusive para o que está no cache; um job apaga os vencidos depois.");
        System.out.println("  » Também entram: lista de domínios maliciosos na criação e não reaproveitar códigos expirados (o link antigo ainda circula).");
    }

    // ---------- helpers ----------

    static String url(int i) {
        return "https://loja.exemplo.com/produtos/" + i + "?utm_source=newsletter&utm_campaign=c" + (i % 97);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
