package systemdesign.casestudies.crawler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Uma "web" gerada, determinística para uma semente. Nada é buscado na internet de verdade.
 *
 * O que ela tem, para o crawler tropeçar:
 *  - sites normais com tamanhos de cauda longa (a maioria pequena, poucos enormes) e popularidade Zipf:
 *    links externos apontam mais para os sites populares;
 *  - links "sujos" para a mesma página: #âncora, host em maiúsculas, barra no fim, parâmetros em outra ordem;
 *  - espelhos: sites que repetem o conteúdo de outro (mesmo texto, URL diferente);
 *  - quase duplicatas: a mesma notícia em 4 páginas do site, cada uma com um rodapé diferente (data, contador);
 *  - robots.txt: alguns sites proíbem /privado/;
 *  - sites lentos: alguns demoram 20 a 40 s para responder;
 *  - armadilhas: um calendário com "próximo dia" infinito e uma loja que põe ?sid=... em todo link.
 *
 * A página é identificada pelo "id canônico" (site + número). Assim a demo sabe, de fora, quantas páginas
 * REAIS o crawler buscou e quantas buscas foram desperdício.
 */
final class SyntheticWeb {

    /** Resposta de um GET. {@code canonical} é o id real da página (para medir), não algo que o crawler vê. */
    record Page(int status, long latencyMs, List<String> links, long contentSeed, int nearDupGroup, String canonical) {
    }

    static final String CALENDAR = "agenda-infinita.example";
    static final String SESSION = "loja-com-sessao.example";

    final int sites;
    final int[] pages;            // páginas por site normal
    final double[] popularity;    // peso Zipf de cada site
    final boolean[] slow;
    final boolean[] hasPrivate;
    final int[] mirrorOf;         // site espelho → site original (ou -1)
    final Map<String, Integer> inDegree = new HashMap<>();   // id canônico → links recebidos (verdade)
    private final long seed;
    private final double[] cumulative;
    private final int totalPages;

    SyntheticWeb(int sites, long seed) {
        this.sites = sites;
        this.seed = seed;
        Random r = new Random(seed);
        pages = new int[sites];
        popularity = new double[sites];
        slow = new boolean[sites];
        hasPrivate = new boolean[sites];
        mirrorOf = new int[sites];
        int total = 0;
        for (int s = 0; s < sites; s++) {
            pages[s] = (int) Math.min(3000, Math.round(5 / Math.pow(1 - r.nextDouble(), 1 / 1.2)));   // Pareto: cauda longa
            popularity[s] = 1.0 / Math.pow(s + 1, 0.9);
            slow[s] = r.nextDouble() < 0.05;
            hasPrivate[s] = r.nextDouble() < 0.10;
            mirrorOf[s] = -1;
            total += pages[s];
        }
        for (int s = sites - sites / 50; s < sites; s++) {      // os últimos 2% são espelhos de sites populares
            mirrorOf[s] = r.nextInt(20);
            pages[s] = pages[mirrorOf[s]];
        }
        totalPages = total;
        cumulative = new double[sites];
        double acc = 0;
        for (int s = 0; s < sites; s++) cumulative[s] = acc += popularity[s];
        for (int s = 0; s < sites; s++) {                       // conta os links recebidos (a "importância" real)
            for (int p = 0; p < pages[s]; p++) {
                for (String l : normalLinks(s, p, new Random(pageSeed(s, p)))) {
                    String c = canonicalOf(l);
                    if (c != null) inDegree.merge(c, 1, Integer::sum);
                }
            }
        }
    }

    static String host(int s) {
        return "site" + s + ".example";
    }

    String seedUrl(int s) {
        return "http://" + host(s) + "/";
    }

    int totalNormalPages() {
        return totalPages;
    }

    private long pageSeed(int s, int p) {
        return mix(seed * 1_000_003L + s * 10_007L + p);
    }

    /** Embaralha a semente. Com sementes vizinhas, o java.util.Random gera sequências parecidas no começo. */
    static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    int randomSiteByPopularity(Random r) {
        double x = r.nextDouble() * cumulative[sites - 1];
        int lo = 0, hi = sites - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cumulative[mid] < x) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Links de uma página de site normal, já com a "sujeira" que aparece em HTML de verdade. */
    private List<String> normalLinks(int s, int p, Random r) {
        List<String> out = new ArrayList<>();
        int n = 6 + r.nextInt(10);
        for (int i = 0; i < n; i++) {
            String url;
            if (r.nextDouble() < 0.7) {
                int target = r.nextDouble() < 0.3 ? 0 : r.nextInt(pages[s]);                 // interno, muito para a home
                url = pageUrl(s, target);
            } else {
                int site = randomSiteByPopularity(r);
                int target = r.nextDouble() < 0.5 ? 0 : r.nextInt(Math.min(pages[site], 20));
                url = pageUrl(site, target);
            }
            out.add(dirty(url, r));
        }
        if (hasPrivate[s]) out.add("http://" + host(s) + "/privado/" + r.nextInt(50));
        if (r.nextDouble() < 0.01) out.add("http://" + CALENDAR + "/agenda?dia=" + r.nextInt(30));
        if (r.nextDouble() < 0.01) out.add("http://" + SESSION + "/produto/" + r.nextInt(200) + "?sid=" + Long.toHexString(r.nextLong()));
        return out;
    }

    static String pageUrl(int s, int p) {
        return p == 0 ? "http://" + host(s) + "/" : "http://" + host(s) + "/artigo/" + p + "?lang=pt&ref=home";
    }

    /** O mesmo destino escrito de jeitos diferentes. */
    private static String dirty(String url, Random r) {
        double x = r.nextDouble();
        if (x < 0.10) return url + "#comentarios";
        if (x < 0.15) return url.replace("http://site", "http://SITE");
        if (x < 0.20) return url.replace("?lang=pt&ref=home", "?ref=home&lang=pt");
        if (x < 0.23) return url.replace("http://", "http://").replace(".example/", ".example:80/");
        return url;
    }

    /** Id real da página para uma URL qualquer (null se não existe). Usado só para medir. */
    String canonicalOf(String rawUrl) {
        String u = rawUrl.toLowerCase();
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        u = u.replace(":80/", "/");
        if (u.contains(CALENDAR)) {
            int i = u.indexOf("dia=");
            return i < 0 ? null : CALENDAR + "#" + u.substring(i + 4).replaceAll("[^-0-9].*", "");
        }
        if (u.contains(SESSION)) {
            int i = u.indexOf("/produto/");
            return i < 0 ? null : SESSION + "#" + u.substring(i + 9).replaceAll("[^0-9].*", "");
        }
        if (!u.startsWith("http://site")) return null;
        int dot = u.indexOf(".example");
        int s;
        try { s = Integer.parseInt(u.substring(11, dot)); } catch (RuntimeException e) { return null; }
        if (s < 0 || s >= sites) return null;
        String path = u.substring(dot + 8);
        if (path.startsWith("/privado/")) return host(s) + "#privado" + path.substring(9);
        if (path.equals("/") || path.isEmpty()) return host(s) + "#0";
        int a = path.indexOf("/artigo/");
        if (a < 0) return null;
        String num = path.substring(a + 8).replaceAll("[^0-9].*", "");
        try {
            int p = Integer.parseInt(num);
            return p < pages[s] ? host(s) + "#" + p : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    boolean robotsDisallows(String host, String path) {
        if (!host.startsWith("site")) return false;
        int s = siteIndex(host);
        return s >= 0 && hasPrivate[s] && path.startsWith("/privado/");
    }

    static int siteIndex(String host) {
        try {
            return Integer.parseInt(host.substring(4, host.indexOf('.')));
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** GET. A latência e o conteúdo são determinísticos para a URL. */
    Page fetch(String url) {
        String canonical = canonicalOf(url);
        Random r = new Random(mix(url.hashCode() * 31L + seed));
        if (canonical == null) return new Page(404, 50 + r.nextInt(100), List.of(), 0, -1, null);
        String host = canonical.substring(0, canonical.indexOf('#'));
        if (host.equals(CALENDAR)) {                                      // armadilha 1: sempre existe um próximo dia
            int day = Integer.parseInt(canonical.substring(canonical.indexOf('#') + 1));
            return new Page(200, 150 + r.nextInt(200), List.of("http://" + CALENDAR + "/agenda?dia=" + (day + 1),
                    "http://" + CALENDAR + "/agenda?dia=" + (day - 1)), 9_000_000_000_000L + day, -1, canonical);
        }
        if (host.equals(SESSION)) {                                       // armadilha 2: um sid novo a cada visita
            int prod = Integer.parseInt(canonical.substring(canonical.indexOf('#') + 1));
            List<String> links = new ArrayList<>();
            for (int i = 0; i < 5; i++) links.add("http://" + SESSION + "/produto/" + ((prod + i * 37) % 200) + "?sid=" + Long.toHexString(r.nextLong()));
            return new Page(200, 150 + r.nextInt(200), links, 8_000_000_000_000L + prod, -1, canonical);
        }
        int s = siteIndex(host);
        long latency = slow[s] ? 20_000 + r.nextInt(20_000) : 100 + r.nextInt(500);
        String rest = canonical.substring(canonical.indexOf('#') + 1);
        if (rest.startsWith("privado")) return new Page(200, latency, List.of(), 7_000_000_000_000L + s, -1, canonical);
        int p = Integer.parseInt(rest);
        int content = mirrorOf[s] >= 0 ? mirrorOf[s] : s;                 // espelho: mesmo conteúdo do original
        long contentSeed = content * 100_000L + p;
        int nearDup = (p % 10 == 3) ? content * 100_000 + p / 40 : -1;   // 10% das páginas, em grupos de 4: mesma notícia, rodapé diferente
        return new Page(200, latency, normalLinks(s, p, new Random(pageSeed(s, p))), contentSeed, nearDup, canonical);
    }

    /** Texto da página como tokens (para hash exato e simhash). */
    List<String> tokens(Page page) {
        List<String> t = new ArrayList<>();
        long base = page.nearDupGroup() >= 0 ? 5_000_000_000_000L + page.nearDupGroup() : page.contentSeed();
        Random r = new Random(mix(base));
        for (int i = 0; i < 300; i++) t.add("w" + r.nextInt(5_000));
        if (page.nearDupGroup() >= 0) {                                  // rodapé que muda: 6 palavras de 300
            Random f = new Random(mix(page.contentSeed()));
            for (int i = 0; i < 6; i++) t.set(294 + i, "rodape" + f.nextInt(1_000_000));
        }
        return t;
    }
}
