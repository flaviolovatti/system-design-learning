package systemdesign.traffic.cdn;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Demo de CDN e cache na borda em 6 cenários.
 * Acompanhe a saída junto com docs/traffic/45-cdn-edge-cache.html.
 */
public class CdnDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_latency();
        scenario2_hitRateAndShield();
        scenario3_ttlAndFreshness();
        scenario4_deploy();
        scenario5_thunderingHerd();
        scenario6_cacheKey();
    }

    // ---------------------------------------------------------------------------------------------

    /** Quanto a distância custa: 3 RTTs até quem responde numa conexão nova. */
    static void scenario1_latency() {
        title("Cenário 1 — Latência por região: origem na Virgínia × PoP perto do usuário (RTTs são premissas)");
        System.out.printf("  %-18s %10s %14s %14s %12s %12s%n", "região", "RTT origem", "sem CDN (nova)", "sem CDN (reuso)", "CDN acerto", "CDN miss");
        for (Geo.Region r : Geo.REGIONS) {
            System.out.printf("  %-18s %8.0f ms %11.0f ms %12.0f ms %9.0f ms %9.0f ms%n", r.name(), r.rttToOriginMs(),
                    Geo.noCdn(r, true), Geo.noCdn(r, false), Geo.cdnHit(true), Geo.cdnMiss(r, true));
        }
        Geo.Region syd = Geo.REGIONS.get(5);
        double expected = 0.9 * Geo.cdnHit(true) + 0.1 * Geo.cdnMiss(syd, true);
        System.out.printf("  Sydney com 90%% de acerto: média de %.0f ms por pedido em conexão nova, contra %.0f ms sem CDN%n", expected, Geo.noCdn(syd, true));
        System.out.println("  » O ganho não é só servir do cache: o handshake TCP + TLS também acontece perto. Mesmo num miss,");
        System.out.println("    o PoP fala com a origem por uma conexão já aberta, e o usuário paga 3 RTTs curtos em vez de 3 longos.");
    }

    // ---------------------------------------------------------------------------------------------

    /** Mais PoPs = cada cache vê menos pedidos de cada objeto: esquenta mais devagar e deixa vencer o TTL. O shield junta tudo de novo. */
    static void scenario2_hitRateAndShield() {
        int catalog = 1_000_000, requests = 4_000_000, popCapacity = 100_000, shieldCapacity = 200_000;
        double duration = 4 * 3_600, ttl = 600;
        title("Cenário 2 — Taxa de acerto × número de PoPs (1 milhão de objetos Zipf 0,8, 4 milhões de pedidos em 4 h, 100 mil objetos por PoP)");
        Zipf probe = new Zipf(catalog, 0.8, 1);
        System.out.printf("  os 1%% mais populares recebem %.1f%% dos pedidos; os 10%% que cabem num PoP, %.1f%%%n",
                100 * probe.shareOfTop(catalog / 100), 100 * probe.shareOfTop(popCapacity));
        System.out.printf("  %5s %15s %18s %20s %22s %22s%n", "PoPs", "pedidos por PoP", "acerto (sem TTL)", "acerto (TTL 10 min)", "à origem sem shield", "à origem com shield");
        for (int pops : new int[]{1, 4, 16, 64}) {
            double[] r = new double[4];
            for (int pass = 0; pass < 2; pass++) {
                double passTtl = pass == 0 ? Double.MAX_VALUE : ttl;
                Zipf zipf = new Zipf(catalog, 0.8, 7);
                Random route = new Random(11);
                EdgeCache[] edge = new EdgeCache[pops];
                for (int i = 0; i < pops; i++) edge[i] = new EdgeCache(popCapacity);
                EdgeCache shield = new EdgeCache(shieldCapacity);
                int warm = requests / 4;
                long counted = 0, hits = 0, toShield = 0, toOrigin = 0;
                for (int i = 0; i < requests; i++) {
                    double t = i * duration / requests;
                    int obj = zipf.next();
                    EdgeCache pop = edge[route.nextInt(pops)];
                    boolean count = i >= warm;
                    if (count) counted++;
                    EdgeCache.Entry e = pop.lookup(obj);
                    if (e != null && e.fresh(t)) {
                        if (count) hits++;
                        continue;
                    }
                    pop.store(obj, 0, t, passTtl);
                    if (count) toShield++;
                    EdgeCache.Entry s = shield.lookup(obj);
                    if (s == null || !s.fresh(t)) {
                        shield.store(obj, 0, t, passTtl);
                        if (count) toOrigin++;
                    }
                }
                if (pass == 0) r[0] = 100.0 * hits / counted;
                else { r[1] = 100.0 * hits / counted; r[2] = 100.0 * toShield / counted; r[3] = 100.0 * toOrigin / counted; }
            }
            System.out.printf("  %5d %15s %17.1f%% %19.1f%% %21.1f%% %21.1f%%%n", pops, fmt(requests / pops), r[0], r[1], r[2], r[3]);
        }
        System.out.println("  contado depois da primeira hora; shield = uma camada regional de 200 mil objetos entre os PoPs e a origem");
        System.out.println("  » Sem TTL e com tráfego de sobra, o LRU acerta o mesmo com 1 ou 16 PoPs: o acerto depende do tamanho do cache.");
        System.out.println("    Com 64 PoPs, cada um recebe pouco e nunca chega a encher. Com TTL, piora com qualquer divisão:");
        System.out.println("    cada PoP pede de novo cada objeto com menos frequência que o prazo, e o objeto vence antes de ser reaproveitado.");
        System.out.println("  » O shield junta os misses de todos os PoPs: a origem recebe ~56% com 1 ou com 64 PoPs.");
    }

    // ---------------------------------------------------------------------------------------------

    /** TTL troca acerto por frescor. stale-while-revalidate e stale-if-error escondem a origem. */
    static void scenario3_ttlAndFreshness() {
        int catalog = 10_000;
        double rate = 500, duration = 3_600, meanChange = 1_800, fetchSec = 0.2;
        title("Cenário 3 — TTL × frescor (10 mil objetos, 500 pedidos/s por 1 h, cada objeto muda em média a cada 30 min)");
        double[][] changes = changeTimes(catalog, meanChange, duration + 1, 21);
        System.out.printf("  %6s %10s %16s %18s %18s %10s%n", "TTL", "acerto", "respostas velhas", "idade p50 / p99", "pedidos à origem", "304");
        for (double ttl : new double[]{0, 10, 60, 300, 3_600}) {
            Zipf zipf = new Zipf(catalog, 0.9, 5);
            Random arrivals = new Random(9);
            EdgeCache pop = new EdgeCache(catalog);
            long total = 0, hits = 0, stale = 0, origin = 0, notModified = 0;
            List<Double> ages = new ArrayList<>();
            for (double t = 0; t < duration; t += exp(arrivals, rate)) {
                int obj = zipf.next();
                total++;
                long current = versionAt(changes[obj], t);
                EdgeCache.Entry e = pop.lookup(obj);
                if (e != null && e.fresh(t)) {
                    hits++;
                    if (e.version < current) {
                        stale++;
                        ages.add(t - changes[obj][(int) e.version]);
                    }
                    continue;
                }
                origin++;
                if (e != null && e.version == current) notModified++;
                pop.store(obj, current, t, ttl);
            }
            double[] a = ages.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            String age = a.length == 0 ? "—" : String.format("%s / %s", secs(pct(a, 50)), secs(pct(a, 99)));
            System.out.printf("  %6s %9.1f%% %15.2f%% %18s %18s %10s%n", secs(ttl), 100.0 * hits / total, 100.0 * stale / total, age, fmt(origin), fmt(notModified));
        }
        System.out.println("  304 = a origem respondeu \"não mudou\" a uma revalidação (If-None-Match): sem corpo, mas ainda uma ida e volta");

        System.out.println();
        System.out.println("  TTL de 60 s, com e sem stale-while-revalidate (SWR) e stale-if-error (SIE); origem fora do ar de 20 a 25 min:");
        System.out.printf("  %-34s %20s %18s %16s %28s%n", "", "esperaram a origem", "respostas velhas", "erros 5xx", "vencidas servidas na queda");
        for (int mode = 0; mode < 3; mode++) {
            boolean swr = mode >= 1, sie = mode == 2;
            Zipf zipf = new Zipf(catalog, 0.9, 5);
            Random arrivals = new Random(9);
            EdgeCache pop = new EdgeCache(catalog);
            double[] inflight = new double[catalog];
            Arrays.fill(inflight, -1);
            long total = 0, waited = 0, stale = 0, errors = 0, staleDuringOutage = 0;
            for (double t = 0; t < duration; t += exp(arrivals, rate)) {
                int obj = zipf.next();
                total++;
                boolean down = t >= 1_200 && t < 1_500;
                long current = versionAt(changes[obj], t);
                if (inflight[obj] >= 0 && inflight[obj] <= t) {          // revalidação em segundo plano terminou
                    pop.store(obj, versionAt(changes[obj], inflight[obj]), inflight[obj], 60);
                    inflight[obj] = -1;
                }
                EdgeCache.Entry e = pop.lookup(obj);
                if (e != null && e.fresh(t)) {
                    if (e.version < current) stale++;
                    continue;
                }
                if (down) {
                    if (e != null && sie) {
                        if (e.version < current) stale++;
                        staleDuringOutage++;
                    } else {
                        errors++;
                    }
                    continue;
                }
                if (e != null && swr) {                                    // serve o velho agora, busca o novo por trás
                    if (e.version < current) stale++;
                    if (inflight[obj] < 0) inflight[obj] = t + fetchSec;
                    continue;
                }
                waited++;
                pop.store(obj, current, t + fetchSec, 60);
            }
            String label = mode == 0 ? "só TTL de 60 s" : mode == 1 ? "+ stale-while-revalidate" : "+ SWR + stale-if-error";
            System.out.printf("  %-34s %20s %17.2f%% %16s %28s%n", label, fmt(waited), 100.0 * stale / total, fmt(errors), fmt(staleDuringOutage));
        }
        System.out.println("  » TTL maior = mais acerto e conteúdo mais velho. Não existe TTL certo: depende de quanto velho é aceitável.");
        System.out.println("  » SWR tira a espera do usuário: quem chega depois do vencimento recebe a cópia velha e o PoP atualiza por trás.");
        System.out.println("  » SIE transforma uma queda da origem em conteúdo um pouco velho, em vez de erro, para o que já estava em cache.");
    }

    // ---------------------------------------------------------------------------------------------

    /** Deploy de um app.js novo: TTL longo × purge × URL versionada. O perigo é HTML e JS de versões diferentes. */
    static void scenario4_deploy() {
        int pops = 20;
        double perPop = 10, after = 600, htmlTtl = 300, jsTtl = 86_400;
        title("Cenário 4 — Deploy: index.html (TTL 5 min) aponta para app.js (TTL 1 dia); 20 PoPs, 10 páginas/s cada, 10 min");
        String[] names = {"nada: só esperar o TTL", "purge só do app.js", "purge do HTML e do app.js", "URL versionada (app.3f9a.js)", "URL versionada + purge do HTML"};
        System.out.printf("  %-32s %16s %14s %26s%n", "", "HTML e JS de", "páginas novas", "última página velha ou");
        System.out.printf("  %-32s %16s %14s %26s%n", "", "versões trocadas", "", "misturada");
        for (int mode = 0; mode < names.length; mode++) {
            Random rnd = new Random(31 + mode);
            boolean purgeJs = mode == 1 || mode == 2, purgeHtml = mode == 2 || mode == 4, versioned = mode >= 3;
            long loads = 0, mixed = 0, fullyNew = 0;
            double lastBad = 0;
            for (int p = 0; p < pops; p++) {
                double htmlStored = -rnd.nextDouble() * htmlTtl;          // cópias guardadas antes do deploy (v1)
                double jsStored = -rnd.nextDouble() * jsTtl;
                long htmlVer = 1, jsVer = 1;
                double htmlPurgeAt = purgeHtml ? 0.2 + rnd.nextDouble() * 4.8 : Double.MAX_VALUE;   // premissa: o purge chega em 0,2 a 5 s
                double jsPurgeAt = purgeJs ? 0.2 + rnd.nextDouble() * 4.8 : Double.MAX_VALUE;
                Set<Long> jsCachedVersions = new HashSet<>(List.of(1L));
                for (double t = exp(rnd, perPop); t < after; t += exp(rnd, perPop)) {
                    loads++;
                    if (t >= htmlStored + htmlTtl || (htmlStored < htmlPurgeAt && t >= htmlPurgeAt)) {
                        htmlStored = t;
                        htmlVer = 2;
                    }
                    long servedJs;
                    if (versioned) {
                        servedJs = htmlVer;                                // o HTML aponta para app.<versão>.js
                        jsCachedVersions.add(servedJs);
                    } else {
                        if (t >= jsStored + jsTtl || (jsStored < jsPurgeAt && t >= jsPurgeAt)) {
                            jsStored = t;
                            jsVer = 2;
                        }
                        servedJs = jsVer;
                    }
                    boolean isMixed = htmlVer != servedJs;
                    if (isMixed) mixed++;
                    if (htmlVer == 2 && servedJs == 2) fullyNew++;
                    else lastBad = Math.max(lastBad, t);
                }
            }
            System.out.printf("  %-32s %15.1f%% %13.1f%% %24s%n", names[mode], 100.0 * mixed / loads, 100.0 * fullyNew / loads,
                    lastBad >= after - 1 ? "ainda no fim (10 min)" : "t = " + secs(lastBad));
        }
        System.out.println("  premissa: o purge leva de 0,2 a 5 s para chegar a cada PoP; a origem continua servindo as versões antigas");
        System.out.println("  » Purge só do JS: quem ainda tem o HTML velho recebe o JS novo. Página quebrada por até 5 min.");
        System.out.println("  » Esperar o TTL é pior: o HTML novo aponta para /app.js, que o PoP guarda velho por até 1 dia.");
        System.out.println("  » Com o hash no nome, cada HTML pede exatamente o JS dele: nunca mistura, e não é preciso purgar JS nenhum.");
    }

    // ---------------------------------------------------------------------------------------------

    /** Um objeto muito popular vence: sem colapsar, todo pedido daqueles 200 ms vai à origem. */
    static void scenario5_thunderingHerd() {
        double rate = 5_000, ttl = 60, fetch = 0.2, duration = 600;
        title("Cenário 5 — Thundering herd: 1 objeto a 5.000 pedidos/s num PoP, TTL de 60 s, origem leva 200 ms, 10 min");
        System.out.printf("  %-36s %18s %18s %14s %26s%n", "", "pedidos à origem", "pico simultâneo", "esperaram", "espera média de quem esperou");
        String[] names = {"sem colapsar pedidos", "request collapsing", "collapsing + stale-while-revalidate"};
        for (int mode = 0; mode < 3; mode++) {
            Random rnd = new Random(41);
            boolean collapse = mode >= 1, swr = mode == 2;
            double expiresAt = -1, pendingDone = -1;
            boolean haveCopy = false;
            long originFetches = 0, waited = 0, total = 0, concurrent = 0, peak = 0;
            List<Double> waits = new ArrayList<>();
            for (double t = 0; t < duration; t += exp(rnd, rate)) {
                total++;
                if (pendingDone >= 0 && t >= pendingDone) {
                    expiresAt = pendingDone + ttl;
                    haveCopy = true;
                    pendingDone = -1;
                    concurrent = 0;
                }
                if (t < expiresAt) {
                    waits.add(0.0);
                    continue;
                }
                if (swr && haveCopy) {                                     // serve o velho; uma busca em segundo plano
                    waits.add(0.0);
                    if (pendingDone < 0) {
                        pendingDone = t + fetch;
                        originFetches++;
                        concurrent = 1;
                        peak = Math.max(peak, concurrent);
                    }
                    continue;
                }
                waited++;
                if (collapse) {
                    if (pendingDone < 0) {
                        pendingDone = t + fetch;
                        originFetches++;
                        concurrent = 1;
                    }
                    waits.add(pendingDone - t);
                } else {
                    originFetches++;
                    concurrent++;
                    if (pendingDone < 0) pendingDone = t + fetch;  // a primeira que voltar preenche o cache
                    waits.add(fetch);
                }
                peak = Math.max(peak, concurrent);
            }
            double waitSum = waits.stream().mapToDouble(Double::doubleValue).sum();
            System.out.printf("  %-36s %18s %18s %14s %23.0f ms%n", names[mode], fmt(originFetches), fmt(peak), fmt(waited), waited == 0 ? 0 : 1000 * waitSum / waited);
        }
        System.out.println("  » Sem colapsar, cada vencimento manda ~1.000 pedidos iguais à origem ao mesmo tempo: é o stampede do exemplo 09.");
        System.out.println("  » Colapsar segura os pedidos iguais atrás de uma só busca: a origem recebe 1 pedido por vencimento.");
        System.out.println("  » Com SWR, depois da primeira busca (cache vazio, os 979 que esperaram) ninguém mais espera: a cópia velha cobre o vencimento.");
    }

    // ---------------------------------------------------------------------------------------------

    /** O que entra na chave de cache decide quantas cópias diferentes existem de cada objeto. */
    static void scenario6_cacheKey() {
        int catalog = 20_000, users = 50_000, requests = 1_000_000, capacity = 4_000;
        title("Cenário 6 — Chave de cache (20 mil objetos Zipf 0,9, 50 mil usuários, 1 milhão de pedidos, PoP com 4 mil objetos)");
        String[] names = {"só o caminho", "caminho + query string", "caminho + cookie de sessão", "Vary: User-Agent", "normalizada (Accept-Encoding)"};
        System.out.printf("  %-32s %12s %16s%n", "chave", "acerto", "chaves distintas");
        for (int mode = 0; mode < names.length; mode++) {
            Zipf zipf = new Zipf(catalog, 0.9, 51);
            Zipf uaDist = new Zipf(500, 1.0, 52);
            Random rnd = new Random(53);
            EdgeCache pop = new EdgeCache(capacity);
            Set<Long> keys = new HashSet<>();
            long hits = 0, buster = 0;
            for (int i = 0; i < requests; i++) {
                long obj = zipf.next();
                int user = rnd.nextInt(users);
                double q = rnd.nextDouble();
                int ua = uaDist.next();
                boolean br = rnd.nextDouble() < 0.8;
                long variant = switch (mode) {
                    case 1 -> q < 0.40 ? 1 + rnd.nextInt(300) : q < 0.45 ? 1_000 + (buster++) : 0;   // utm_campaign; cache-buster ?_=timestamp
                    case 2 -> 1 + user;
                    case 3 -> 1 + ua;
                    case 4 -> br ? 1 : 2;
                    default -> 0;
                };
                long key = variant * 100_000L + obj;
                keys.add(key);
                if (pop.lookup(key) != null) hits++;
                else pop.store(key, 0, 0, Double.MAX_VALUE);
            }
            System.out.printf("  %-32s %11.1f%% %16s%n", names[mode], 100.0 * hits / requests, fmt(keys.size()));
        }
        System.out.println("  query string: 40% dos pedidos com utm_campaign (300 campanhas) e 5% com cache-buster único;");
        System.out.println("  User-Agent: 500 variantes com popularidade Zipf; normalizada: só br (80%) ou gzip (20%)");
        System.out.println("  » Cada pedaço a mais na chave divide o mesmo objeto em cópias que o PoP guarda e busca separadas.");
        System.out.println("  » Para conteúdo estático: ignorar utm e cookies, e variar só pelo que muda os bytes (a compressão).");
    }

    // ---------- helpers ----------

    static double[][] changeTimes(int n, double meanSec, double until, long seed) {
        Random rnd = new Random(seed);
        double[][] out = new double[n][];
        for (int i = 0; i < n; i++) {
            List<Double> ts = new ArrayList<>();
            for (double t = exp(rnd, 1 / meanSec); t < until; t += exp(rnd, 1 / meanSec)) ts.add(t);
            out[i] = ts.stream().mapToDouble(Double::doubleValue).toArray();
        }
        return out;
    }

    /** Versão do objeto no instante t = quantas mudanças já aconteceram (0 = a original). */
    static long versionAt(double[] changes, double t) {
        int lo = 0, hi = changes.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (changes[mid] <= t) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    static double exp(Random rnd, double rate) {
        return -Math.log(1 - rnd.nextDouble()) / rate;
    }

    static double pct(double[] sorted, double p) {
        if (sorted.length == 0) return 0;
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(p / 100 * sorted.length) - 1)];
    }

    static String secs(double s) {
        if (s >= 3_600) return String.format("%.0f h", s / 3_600);
        if (s >= 60) return String.format("%.1f min", s / 60);
        return String.format("%.1f s", s);
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
