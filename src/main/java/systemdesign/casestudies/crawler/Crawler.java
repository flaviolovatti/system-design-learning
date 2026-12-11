package systemdesign.casestudies.crawler;

import systemdesign.storage.bloomfilter.BloomFilter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;

/**
 * Um crawler com relógio simulado (eventos discretos). Cada opção liga ou desliga uma peça:
 *
 *  FRONTEIRA     uma fila por host ("back queues" do Mercator). Entre os hosts liberados, escolhe o próximo
 *                por ordem de chegada (BFS) ou pela prioridade (quantos links apontando para a URL já vimos).
 *  POLITENESS    no máximo uma requisição por vez a cada host e {@code hostDelayMs} entre o fim de uma e o
 *                começo da próxima. Desligada, tudo vai para uma fila global única.
 *  ROBOTS        respeitar o robots.txt (aqui, /privado/ em alguns sites).
 *  DEDUP DE URL  normalizar antes de comparar; lembrar o que já foi visto num HashSet ou num Bloom filter.
 *  CONTEÚDO      não guardar de novo uma página cujo texto já foi visto (hash exato ou simhash).
 *  LIMITES       profundidade máxima e páginas por host, contra armadilhas.
 *  TIMEOUT       desistir de quem demora demais, para não prender um fetcher.
 *  WORKERS       N máquinas; cada URL vai para hash(host) % N ou hash(url) % N. A politeness é local a cada
 *                máquina, então só funciona se o mesmo host cair sempre na mesma.
 */
final class Crawler {

    enum UrlDedup { NONE, HASHSET, BLOOM }

    enum ContentDedup { NONE, EXACT, SIMHASH }

    enum Partition { HOST, URL }

    static final class Config {
        int fetchers = 200;
        boolean politeness = true;
        long hostDelayMs = 1_000;
        boolean priority = false;
        boolean normalize = true;
        boolean stripSession = true;
        UrlDedup urlDedup = UrlDedup.HASHSET;
        double bloomFpp = 0.01;
        int bloomCapacity = 200_000;
        boolean robots = true;
        ContentDedup content = ContentDedup.SIMHASH;
        int maxDepth = Integer.MAX_VALUE;
        int maxPagesPerHost = Integer.MAX_VALUE;
        long timeoutMs = 10_000;
        int budget = 20_000;
        int workers = 1;
        Partition partition = Partition.HOST;
        int seeds = 50;
    }

    /** O que a demo mede numa execução. */
    static final class Stats {
        int fetches, ok, notFound, timeouts, disallowed, duplicateFetches, trapFetches;
        int storedPages, exactDupesSkipped, nearDupesSkipped, wrongMerges;
        long urlsSeen, bloomSkipped, seenBytes;
        final Set<String> realPages = new HashSet<>();
        long elapsedMs;
        int maxPerHostPerSecond, hostsOverloaded, politenessViolations;
        long slowSlotMs;
        int[] perWorker;
        int maxFrontier, distinctTexts;

        double pagesPerSecond() {
            return elapsedMs == 0 ? 0 : fetches * 1000.0 / elapsedMs;
        }
    }

    private record Entry(String url, int depth, long seq, int score) {
    }

    private record Done(long at, Entry entry, String key, SyntheticWeb.Page page, boolean timedOut) {
    }

    private final SyntheticWeb web;
    private final Config cfg;
    final Stats stats = new Stats();

    private record ReadyItem(String key, int score, long seq) {
    }

    private record Wake(long at, String key) {
    }

    private final Map<String, Queue<Entry>> queues = new HashMap<>();
    private final PriorityQueue<ReadyItem> ready;
    private final PriorityQueue<Wake> waiting = new PriorityQueue<>((a, b) -> Long.compare(a.at(), b.at()));
    private final Set<String> readyKeys = new HashSet<>(), busy = new HashSet<>(), waitingKeys = new HashSet<>();
    private final Map<String, Long> nextAllowed = new HashMap<>();
    private final PriorityQueue<Done> inFlight = new PriorityQueue<>((a, b) -> Long.compare(a.at(), b.at()));
    private final Set<String> seen = new HashSet<>(), fetched = new HashSet<>();
    private final BloomFilter bloom;
    private final Map<String, Integer> inLinks = new HashMap<>();
    private final Map<String, Integer> perHost = new HashMap<>();
    private final Map<String, Long> lastHit = new HashMap<>();
    private final Map<String, ArrayDeque<Long>> hitWindow = new HashMap<>();
    private final Set<String> overloaded = new HashSet<>();
    private final Map<Long, Long> exactOwner = new HashMap<>();
    private final SimHash.Index simIndex = new SimHash.Index(3);
    private final Map<Long, Long> simOwner = new HashMap<>();
    private final Set<Long> distinctTexts = new HashSet<>();
    private long seq, now;
    private int frontierSize;

    Crawler(SyntheticWeb web, Config cfg) {
        this.web = web;
        this.cfg = cfg;
        this.bloom = cfg.urlDedup == UrlDedup.BLOOM ? BloomFilter.forCapacity(cfg.bloomCapacity, cfg.bloomFpp) : null;
        this.ready = new PriorityQueue<>((a, b) -> cfg.priority && a.score() != b.score()
                ? Integer.compare(b.score(), a.score()) : Long.compare(a.seq(), b.seq()));
        stats.perWorker = new int[cfg.workers];
    }

    Stats run() {
        for (int s = 0; s < cfg.seeds; s++) discover(web.seedUrl(s), 0);
        int free = cfg.fetchers;
        while (stats.fetches < cfg.budget) {
            promoteWaiting();
            String key;
            while (free > 0 && stats.fetches < cfg.budget && (key = pollReady()) != null) {
                if (startFetch(key)) free--;
            }
            long next = Long.MAX_VALUE;
            if (!inFlight.isEmpty()) next = inFlight.peek().at();
            if (!waiting.isEmpty()) next = Math.min(next, waiting.peek().at());
            if (next == Long.MAX_VALUE) break;
            now = Math.max(now, next);
            while (!inFlight.isEmpty() && inFlight.peek().at() <= now) {
                complete(inFlight.poll());
                free++;
            }
        }
        while (!inFlight.isEmpty()) {                     // termina o que já começou
            Done d = inFlight.poll();
            now = Math.max(now, d.at());
            complete(d);
        }
        stats.elapsedMs = now;
        stats.hostsOverloaded = overloaded.size();
        stats.distinctTexts = distinctTexts.size();
        stats.seenBytes = bloom != null ? bloom.sizeInBytes() : seen.stream().mapToLong(u -> 40 + 2L * u.length()).sum();
        return stats;
    }

    // ---------- fronteira ----------

    private String keyFor(String url) {
        if (!cfg.politeness) return "*";
        String host = UrlNormalizer.hostOf(url);
        return worker(url, host) + "|" + host;          // politeness é local a cada worker
    }

    private int worker(String url, String host) {
        if (cfg.workers == 1) return 0;
        String k = cfg.partition == Partition.HOST ? host : url;
        return Math.floorMod(SimHash.hash64(k), cfg.workers);
    }

    private void discover(String raw, int depth) {
        String url = cfg.normalize ? UrlNormalizer.normalize(raw, cfg.stripSession) : raw;
        String host = UrlNormalizer.hostOf(url);
        if (cfg.robots && web.robotsDisallows(host, UrlNormalizer.pathOf(url))) return;
        if (depth > cfg.maxDepth) return;
        int score = inLinks.merge(url, 1, Integer::sum);
        boolean already;
        if (cfg.urlDedup == UrlDedup.NONE) already = false;
        else if (cfg.urlDedup == UrlDedup.HASHSET) already = !seen.add(url);
        else {
            already = bloom.mightContain(url);
            boolean reallySeen = !seen.add(url);              // só para medir os falsos positivos
            if (already && !reallySeen) stats.bloomSkipped++;
            if (!already) bloom.add(url);
        }
        if (already) {
            if (cfg.priority && !fetched.contains(url) && seen.contains(url)) push(url, depth, score);   // sobe a prioridade
            return;
        }
        if (perHost.merge(host, 1, Integer::sum) > cfg.maxPagesPerHost) return;
        stats.urlsSeen++;
        push(url, depth, score);
    }

    private void push(String url, int depth, int score) {
        String key = keyFor(url);
        Queue<Entry> q = queues.computeIfAbsent(key, k -> cfg.priority
                ? new PriorityQueue<>((x, y) -> x.score() != y.score() ? Integer.compare(y.score(), x.score()) : Long.compare(x.seq(), y.seq()))
                : new ArrayDeque<>());
        Entry e = new Entry(url, depth, seq++, score);
        q.add(e);
        frontierSize++;
        stats.maxFrontier = Math.max(stats.maxFrontier, frontierSize);
        if (readyKeys.contains(key)) {
            if (q.peek() == e) ready.add(new ReadyItem(key, e.score(), e.seq()));   // virou o topo: entra de novo no heap
        } else if (!busy.contains(key) && !waitingKeys.contains(key)) {
            long at = nextAllowed.getOrDefault(key, 0L);
            if (at > now) {                                   // o host ainda está no intervalo da última busca
                waiting.add(new Wake(at, key));
                waitingKeys.add(key);
            } else {
                markReady(key);
            }
        }
    }

    private void markReady(String key) {
        Entry top = queues.get(key).peek();
        readyKeys.add(key);
        ready.add(new ReadyItem(key, top.score(), top.seq()));
    }

    /** Próximo host liberado. Itens velhos do heap (o topo da fila mudou) são descartados. */
    private String pollReady() {
        while (!ready.isEmpty()) {
            ReadyItem it = ready.poll();
            if (!readyKeys.contains(it.key())) continue;
            Entry top = queues.get(it.key()).peek();
            if (top == null) { readyKeys.remove(it.key()); continue; }
            if (top.seq() != it.seq()) continue;
            readyKeys.remove(it.key());
            return it.key();
        }
        return null;
    }

    private void promoteWaiting() {
        while (!waiting.isEmpty() && waiting.peek().at() <= now) {
            String key = waiting.poll().key();
            waitingKeys.remove(key);
            if (!queues.get(key).isEmpty()) markReady(key);
        }
    }

    // ---------- busca ----------

    private boolean startFetch(String key) {
        Queue<Entry> q = queues.get(key);
        Entry e = q.poll();
        frontierSize--;
        while (e != null && cfg.priority && fetched.contains(e.url())) { e = q.poll(); frontierSize--; }   // entradas velhas de prioridade
        if (e == null) { frontierSize++; return false; }
        if (cfg.politeness) busy.add(key);
        else if (!q.isEmpty()) markReady(key);
        fetched.add(e.url());
        SyntheticWeb.Page page = web.fetch(e.url());
        boolean timedOut = page.latencyMs() > cfg.timeoutMs;
        long took = Math.min(page.latencyMs(), cfg.timeoutMs);
        if (page.latencyMs() >= 20_000) stats.slowSlotMs += took;
        stats.fetches++;
        stats.perWorker[worker(e.url(), UrlNormalizer.hostOf(e.url()))]++;
        recordHit(UrlNormalizer.hostOf(e.url()));
        inFlight.add(new Done(now + took, e, key, page, timedOut));
        return true;
    }

    /** Mede a carga real em cada host: requisições num mesmo segundo e intervalos menores que o combinado. */
    private void recordHit(String host) {
        Long last = lastHit.put(host, now);
        if (last != null && now - last < cfg.hostDelayMs) stats.politenessViolations++;
        ArrayDeque<Long> w = hitWindow.computeIfAbsent(host, h -> new ArrayDeque<>());
        w.addLast(now);
        while (!w.isEmpty() && w.peekFirst() <= now - 1000) w.removeFirst();
        stats.maxPerHostPerSecond = Math.max(stats.maxPerHostPerSecond, w.size());
        if (w.size() > 1) overloaded.add(host);
    }

    private void complete(Done d) {
        if (cfg.politeness) {
            busy.remove(d.key());
            nextAllowed.put(d.key(), d.at() + cfg.hostDelayMs);
            if (!queues.get(d.key()).isEmpty()) {
                waiting.add(new Wake(d.at() + cfg.hostDelayMs, d.key()));
                waitingKeys.add(d.key());
            }
        }
        SyntheticWeb.Page page = d.page();
        if (d.timedOut()) { stats.timeouts++; return; }
        if (page.status() != 200) { stats.notFound++; return; }
        stats.ok++;
        String canonical = page.canonical();
        if (canonical.contains("#privado")) stats.disallowed++;
        if (canonical.startsWith(SyntheticWeb.CALENDAR) || canonical.startsWith(SyntheticWeb.SESSION)) stats.trapFetches++;
        if (stats.realPages.add(canonical)) storeContent(page);
        else stats.duplicateFetches++;           // a mesma página por outra URL: o crawler só descobre depois de baixar
        for (String link : page.links()) discover(link, d.entry().depth() + 1);   // e os links dela seguem valendo
    }

    /** Guarda a página, a não ser que o conteúdo já exista. Devolve false se era duplicata. */
    private boolean storeContent(SyntheticWeb.Page page) {
        long truth = page.nearDupGroup() >= 0 ? -1L - page.nearDupGroup() : page.contentSeed();   // o "mesmo texto" de verdade
        distinctTexts.add(truth);
        if (cfg.content == ContentDedup.NONE) { stats.storedPages++; return true; }
        List<String> tokens = web.tokens(page);
        long exact = SimHash.exact(tokens);
        Long owner = exactOwner.putIfAbsent(exact, truth);
        if (owner != null) {
            stats.exactDupesSkipped++;
            if (owner != truth) stats.wrongMerges++;
            return true;        // a página existe e os links dela contam; só o conteúdo não é guardado de novo
        }
        if (cfg.content == ContentDedup.SIMHASH) {
            long fp = SimHash.simhash(tokens);
            Long match = simIndex.findOrAdd(fp);
            if (match != null) {
                stats.nearDupesSkipped++;
                if (simOwner.get(match) != truth) stats.wrongMerges++;
                return true;
            }
            simOwner.put(fp, truth);
        }
        stats.storedPages++;
        return true;
    }

    /** Páginas reais de sites normais buscadas (sem armadilhas e sem /privado/). */
    int normalPagesFetched() {
        return (int) stats.realPages.stream().filter(p -> p.startsWith("site") && !p.contains("#privado")).count();
    }

    long simComparisons() {
        return simIndex.comparisons;
    }

    /** Fração das {@code topK} páginas mais linkadas da web que foram buscadas. */
    double importantCoverage(int topK) {
        List<Map.Entry<String, Integer>> all = new ArrayList<>(web.inDegree.entrySet());
        all.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        int found = 0;
        for (int i = 0; i < topK && i < all.size(); i++) if (stats.realPages.contains(all.get(i).getKey())) found++;
        return (double) found / Math.min(topK, all.size());
    }
}
